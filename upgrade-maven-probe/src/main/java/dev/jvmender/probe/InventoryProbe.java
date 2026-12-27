package dev.jvmender.probe;

import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.InputLocation;
import org.apache.maven.model.Profile;
import org.apache.maven.project.*;
import org.apache.maven.rtinfo.RuntimeInformation;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.resolution.ArtifactDescriptorPolicy;
import org.eclipse.aether.resolution.ArtifactDescriptorException;
import org.eclipse.aether.transfer.ArtifactTransferException;
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/** Runs inside Maven 3.9. Export selected fields only, never serialize settings or the full model. */
public final class InventoryProbe extends AbstractMavenLifecycleParticipant {
    private ProjectDependenciesResolver resolver;
    private RuntimeInformation runtime;
    private Path root;

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        String output = System.getProperty("jvmender.report");
        if (output == null) return;
        try {
            root = Paths.get(session.getExecutionRootDirectory()).toRealPath();
            Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
            Element report = doc.createElement("inventory");
            doc.appendChild(report);
            report.setAttribute("maven", runtime.getMavenVersion());
            report.setAttribute("jdk", System.getProperty("java.runtime.version"));
            report.setAttribute("vendor", System.getProperty("java.vendor"));

            DefaultRepositorySystemSession repository = new DefaultRepositorySystemSession(session.getRepositorySession());
            repository.setConfigProperty(ConflictResolver.CONFIG_PROP_VERBOSE, true);
            repository.setConfigProperty(DependencyManagerUtils.CONFIG_PROP_VERBOSE, true);
            repository.setArtifactDescriptorPolicy((s, r) -> ArtifactDescriptorPolicy.STRICT);
            for (MavenProject project : session.getProjects()) {
                Element module = child(report, "module");
                String path = relative(project.getBasedir().getCanonicalPath());
                if (path == null) throw new IllegalArgumentException("External module");
                module.setAttribute("path", path.isEmpty() ? "." : path);
                module.setAttribute("id", project.getGroupId() + ":" + project.getArtifactId() + ":" + project.getVersion());
                Set<String> profiles = new TreeSet<>();
                for (List<String> ids : project.getInjectedProfileIds().values()) profiles.addAll(ids);
                for (Profile profile : project.getActiveProfiles()) profiles.add(profile.getId());
                module.setAttribute("profiles", String.join(",", profiles));
                toolchains(project, module);
                modelReferences(project, module);

                DefaultDependencyResolutionRequest request = new DefaultDependencyResolutionRequest(project, repository);
                // Reactor artifacts have POMs, but their binaries do not exist before package.
                request.setResolutionFilter((node, parents) -> node.getData().get(ConflictResolver.NODE_DATA_WINNER) == null
                        && !session.getProjectMap().containsKey(gav(node.getArtifact())));
                try {
                    DependencyNode graph = resolver.resolve(request).getDependencyGraph();
                    for (DependencyNode node : graph.getChildren()) {
                        visit(module, node, project, true);
                    }
                } catch (DependencyResolutionException e) {
                    module.setAttribute("missing", missingArtifact(e));
                    break;
                }
            }
            // Some JDK 8 transformers interpret '#' in a temporary path as a URI fragment.
            try (java.io.OutputStream stream = Files.newOutputStream(Paths.get(output))) {
                TransformerFactory.newInstance().newTransformer().transform(new DOMSource(doc), new StreamResult(stream));
            }
        } catch (Exception e) {
            throw new MavenExecutionException("Cannot capture Maven model", e);
        }
    }

    private static String missingArtifact(DependencyResolutionException failure) {
        DependencyResolutionResult result = failure.getResult();
        if (!result.getUnresolvedDependencies().isEmpty()) {
            return gav(result.getUnresolvedDependencies().get(0).getArtifact());
        }
        List<Exception> failures = new ArrayList<>(result.getCollectionErrors());
        failures.add(failure);
        for (Throwable exception : failures) {
            for (Throwable t = exception; t != null; t = t.getCause()) {
                if (t instanceof ArtifactDescriptorException) {
                    return gav(((ArtifactDescriptorException) t).getResult().getArtifact());
                }
                if (t instanceof ArtifactTransferException) return gav(((ArtifactTransferException) t).getArtifact());
            }
        }
        return "descriptor";
    }

    private void visit(Element parent, DependencyNode node, MavenProject project, boolean direct) {
        Artifact a = node.getArtifact();
        Element item = child(parent, "dependency");
        String type = a.getProperty("type", a.getExtension());
        String id = a.getGroupId() + ":" + a.getArtifactId() + ":" + type
                + (a.getClassifier().isEmpty() ? "" : ":" + a.getClassifier());
        item.setAttribute("id", id);
        item.setAttribute("version", a.getVersion());
        item.setAttribute("scope", node.getDependency().getScope());
        DependencyNode winner = (DependencyNode) node.getData().get(ConflictResolver.NODE_DATA_WINNER);
        if (winner != null) {
            item.setAttribute("winner", winner.getArtifact().getVersion());
            return;
        }
        String before = DependencyManagerUtils.getPremanagedVersion(node);
        if (before != null) item.setAttribute("before", before);
        if (direct) {
            for (Dependency d : project.getDependencies()) {
                if (id.equals(d.getManagementKey())) {
                    origin(item, d.getLocation("version"), project);
                    break;
                }
            }
        } else if (project.getDependencyManagement() != null) {
            for (Dependency d : project.getDependencyManagement().getDependencies()) {
                if (id.equals(d.getManagementKey()) && a.getVersion().equals(d.getVersion())) {
                    origin(item, d.getLocation("version"), project);
                    break;
                }
            }
        }
        for (DependencyNode nested : node.getChildren()) visit(item, nested, project, false);
    }

    private void origin(Element item, InputLocation location, MavenProject project) {
        if (location == null || location.getSource() == null) return;
        String model = location.getSource().getModelId();
        String kind = "bom";
        for (MavenProject p = project; p != null; p = p.getParent()) {
            if (model.equals(p.getGroupId() + ":" + p.getArtifactId() + ":" + p.getVersion())) {
                kind = p == project ? "direct" : "parent";
                break;
            }
        }
        location(child(item, "origin"), location, kind);
    }

    private void location(Element element, InputLocation location, String kind) {
        element.setAttribute("kind", kind);
        element.setAttribute("model", location.getSource().getModelId());
        element.setAttribute("line", String.valueOf(location.getLineNumber()));
        String path = relative(location.getSource().getLocation());
        if (path != null) element.setAttribute("file", path);
    }

    private String relative(String file) {
        if (file == null) return null;
        Path path = Paths.get(file).toAbsolutePath().normalize();
        return path.startsWith(root) ? root.relativize(path).toString().replace(File.separatorChar, '/') : null;
    }

    // Imports disappear from the effective POM. Use Maven's selected model origins,
    // even for an aggregator with no dependencies of its own.
    private static void modelReferences(MavenProject project, Element module) {
        Set<String> models = new TreeSet<>();
        if (project.getDependencyManagement() != null) {
            for (Dependency d : project.getDependencyManagement().getDependencies()) {
                InputLocation version = d.getLocation("version");
                if (version != null && version.getSource() != null && version.getSource().getModelId() != null) {
                    models.add(version.getSource().getModelId());
                }
            }
        }
        for (String id : models) child(module, "managedModel").setAttribute("id", id);
        org.apache.maven.model.Plugin boot = project.getPlugin("org.springframework.boot:spring-boot-maven-plugin");
        module.setAttribute("bootPlugin", boot == null || boot.getVersion() == null ? "" : boot.getVersion());
    }

    private void toolchains(MavenProject project, Element module) {
        Properties properties = project.getProperties();
        String target = first(config(project, "compiler", "release"), properties.getProperty("maven.compiler.release"),
                config(project, "compiler", "target"), properties.getProperty("maven.compiler.target"));
        if (target != null) module.setAttribute("compile", target);
        String test = config(project, "surefire", "jdkToolchain", "version");
        if (test != null) module.setAttribute("test", test);
        if (config(project, "surefire", "jvm") != null) module.setAttribute("customJvm", "true");

        // Preserve Maven's chosen property location, including inherited and profile overrides.
        InputLocation locations = project.getModel().getLocation("properties");
        if (locations != null) {
            for (String key : properties.stringPropertyNames()) {
                InputLocation entry = locations.getLocation(key);
                if (entry != null && entry.getSource() != null && relative(entry.getSource().getLocation()) != null) {
                    Element prop = child(module, "property");
                    prop.setAttribute("name", key);
                    location(prop, entry, "property");
                }
            }
        }
        for (MavenProject p = project; p != null; p = p.getParent()) {
            if (p.getFile() == null || relative(p.getFile().getAbsolutePath()) == null) {
                module.setAttribute("externalParent", p.getGroupId() + ":" + p.getArtifactId() + ":" + p.getVersion());
                break;
            }
            Element parent = child(module, "pom");
            parent.setAttribute("file", relative(p.getFile().getAbsolutePath()));
            Set<String> profiles = new TreeSet<>();
            for (Profile profile : p.getActiveProfiles()) profiles.add(profile.getId());
            parent.setAttribute("profiles", String.join(",", profiles));
        }
    }

    private static String config(MavenProject project, String name, String... path) {
        org.apache.maven.model.Plugin plugin = project.getPlugin("org.apache.maven.plugins:maven-" + name + "-plugin");
        if (plugin == null) return null;
        Xpp3Dom config = (Xpp3Dom) plugin.getConfiguration();
        for (String key : path) {
            if (config == null) return null;
            config = config.getChild(key);
        }
        return config == null ? null : config.getValue();
    }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isEmpty()) return value;
        return null;
    }

    private static String gav(Artifact a) {
        return a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getVersion();
    }

    private static Element child(Element parent, String tag) {
        Element element = parent.getOwnerDocument().createElement(tag);
        parent.appendChild(element);
        return element;
    }
}
