package dev.jvmender.analyzer;

import dev.jvmender.core.Inventory.Declaration;
import org.w3c.dom.Element;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

import static dev.jvmender.analyzer.ReportReader.children;

/** Maven selects the source and line. The raw POM supplies the expression and structural locator. */
final class Declarations {
    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([\\w.-]+)}");
    private static final String BOOT_PARENT = "org.springframework.boot:spring-boot-starter-parent";
    private static final String BOOT_PLUGIN = "org.springframework.boot:spring-boot-maven-plugin";
    private static final String PLUGINS = "project/build/plugins/plugin";
    private static final String BOOT_VERSION = PLUGINS + "[" + BOOT_PLUGIN + "]/version";
    private static final String TEST_VERSION = PLUGINS
            + "[org.apache.maven.plugins:maven-surefire-plugin]/configuration/jdkToolchain/version";
    private static final String COMPILER = PLUGINS + "[org.apache.maven.plugins:maven-compiler-plugin]/configuration/";
    private static final Pattern FRAMEWORK_VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+([.-][A-Za-z0-9.-]+)?");
    private static final Pattern JDK_VERSION = Pattern.compile("(1\\.)?[0-9]{1,2}");
    private static final Pattern PROFILE = Pattern.compile("project/profiles/profile\\[([\\w.+-]+)]/");
    private final Path source;
    private final Map<String, List<Value>> files = new HashMap<>();
    private final List<String> ancestors;
    private final Map<String, Element> properties = new HashMap<>();
    private final Map<String, List<String>> profiles = new HashMap<>();
    private final Set<String> managedModels = new HashSet<>();
    private final String externalParent;
    private final String bootPlugin;

    Declarations(Path source, Element module) {
        this.source = source;
        ancestors = children(module, "pom").stream().map(e -> e.getAttribute("file")).toList();
        for (Element pom : children(module, "pom")) {
            profiles.put(pom.getAttribute("file"), Arrays.asList(pom.getAttribute("profiles").split(",")));
        }
        for (Element e : children(module, "managedModel")) managedModels.add(e.getAttribute("id"));
        externalParent = module.getAttribute("externalParent");
        bootPlugin = module.getAttribute("bootPlugin");
        for (Element p : children(module, "property")) properties.put(p.getAttribute("name"), p);
    }

    /** Keep only concrete, local control points. Maven selects the active property declaration. */
    List<Declaration> buildEvidence(String model, String compile, String test) throws IOException {
        List<Declaration> evidence = new ArrayList<>();
        Declaration target = null;
        int best = Integer.MAX_VALUE;
        for (String pom : ancestors) {
            for (Value v : values(pom)) {
                if (activeImport(pom, v)) {
                    modelVersion(evidence, "bomVersion", pom, v);
                } else if (v.locator.equals("project/parent/version") && pom.equals(ancestors.getLast())) {
                    modelVersion(evidence, "parentVersion", pom, v);
                }
                String kind = null;
                if (FRAMEWORK_VERSION.matcher(v.raw).matches()) {
                    if (v.locator.equals("project/parent/version") && v.ga.equals(BOOT_PARENT)
                            && externalParent.equals(v.ga + ":" + v.raw)) kind = "bootParent";
                    if (v.locator.equals(BOOT_VERSION) && bootPlugin.equals(v.raw)) kind = "bootPlugin";
                } else if (JDK_VERSION.matcher(v.raw).matches()) {
                    if (v.locator.equals(TEST_VERSION) && v.raw.equals(test)) kind = "testJdk";
                    if (v.raw.equals(compile)) {
                        int priority = targetPriority(pom, v);
                        if (priority < best) {
                            best = priority;
                            target = new Declaration("javaTarget", pom, model, v.locator, v.line, v.raw);
                        }
                    }
                }
                if (kind != null) evidence.add(new Declaration(kind, pom, model, v.locator, v.line, v.raw));
            }
        }
        if (target != null) evidence.add(target);
        return evidence;
    }

    private boolean activeImport(String file, Value value) {
        if (!value.imported) return false;
        var profile = PROFILE.matcher(value.locator);
        String prefix = "project/";
        if (profile.lookingAt()) {
            if (!profiles.get(file).contains(profile.group(1))) return false;
            prefix = profile.group();
        }
        return value.locator.equals(prefix + "dependencyManagement/dependencies/dependency[" + value.ga + "]/version");
    }

    // Only an exact local control chain confirmed by Maven is editable. Never
    // substitute a managed component's version for the BOM's own version.
    private void modelVersion(List<Declaration> evidence, String kind, String pom, Value value) throws IOException {
        if (!value.ga.matches("[\\w.-]+:[\\w.-]+")) return;
        var chain = new ArrayList<Declaration>();
        add(chain, kind, pom, value.ga, value);
        for (int i = 1; i < chain.size(); i++) {
            var ref = PROPERTY.matcher(chain.get(i - 1).raw());
            if (!ref.matches() || !chain.get(i).locator().endsWith("/properties/" + ref.group(1))) return;
        }
        var point = chain.getLast();
        if (!point.raw().matches("[0-9][\\w.+-]{0,127}")) return;
        String id = value.ga + ":" + point.raw();
        if (value.imported ? managedModels.contains(id) : externalParent.equals(id)) {
            evidence.add(new Declaration(kind, point.file(), value.ga, point.locator(), point.line(), point.raw()));
        }
    }

    // Match the Maven probe's release/target order when multiple declarations hold the same value.
    private int targetPriority(String pom, Value v) {
        if (v.locator.equals(COMPILER + "release")) return 0;
        if (v.locator.equals(COMPILER + "target")) return 2;
        String key = v.locator.substring(v.locator.lastIndexOf('/') + 1);
        Element chosen = properties.get(key);
        if (chosen == null || !pom.equals(chosen.getAttribute("file"))
                || v.line != Integer.parseInt(chosen.getAttribute("line"))
                || !v.locator.endsWith("/properties/" + key)) return Integer.MAX_VALUE;
        return switch (key) {
            case "maven.compiler.release" -> 1;
            case "maven.compiler.target" -> 3;
            case "java.version" -> 4;
            default -> Integer.MAX_VALUE;
        };
    }

    List<Declaration> find(Element dependency) throws IOException {
        var result = new ArrayList<Declaration>();
        String ga = ga(dependency.getAttribute("id"));
        for (Element origin : children(dependency, "origin")) {
            String model = origin.getAttribute("model");
            String kind = origin.getAttribute("kind");
            String file = origin.getAttribute("file");
            int line = Integer.parseInt(origin.getAttribute("line"));
            if (!file.isEmpty()) {
                for (Value v : values(file)) {
                    if (v.line == line && v.ga.equals(ga)) {
                        String type = kind.equals("direct") && v.locator.contains("/dependencyManagement/")
                                ? "management" : kind;
                        add(result, type, file, model, v);
                        break;
                    }
                }
            }
            if (result.isEmpty()) {
                result.add(new Declaration(kind, null, model,
                        "dependencyManagement/dependencies/dependency[" + ga + "]/version", line, null));
            }
            if (kind.equals("bom") || file.isEmpty()) {
                // External models are read-only. Locate the import or nearest editable parent reference.
                Value parent = null;
                String parentFile = null;
                for (String pom : ancestors) {
                    for (Value v : values(pom)) {
                        if (activeImport(pom, v) && v.ga.equals(ga(model))) {
                            add(result, "import", pom, model, v);
                            return result;
                        }
                        if (v.locator.equals("project/parent/version")) {
                            parent = v;
                            parentFile = pom;
                        }
                    }
                }
                if (parent != null) add(result, "parentReference", parentFile, parent.ga, parent);
            }
        }
        return List.copyOf(result);
    }

    private void add(List<Declaration> result, String kind, String file, String model, Value value) throws IOException {
        result.add(new Declaration(kind, file, model, value.locator, value.line, value.raw));
        Set<String> visited = new HashSet<>();
        var queue = new ArrayDeque<String>();
        queue.add(value.raw);
        while (!queue.isEmpty()) {
            var matcher = PROPERTY.matcher(queue.remove());
            while (matcher.find()) {
                String name = matcher.group(1);
                Element p = properties.get(name);
                if (p == null || !visited.add(name)) continue;
                String path = p.getAttribute("file");
                int line = Integer.parseInt(p.getAttribute("line"));
                for (Value prop : values(path)) {
                    if (prop.line == line && prop.locator.endsWith("/properties/" + name)) {
                        result.add(new Declaration("property", path, p.getAttribute("model"),
                                prop.locator, line, prop.raw));
                        queue.add(prop.raw);
                        break;
                    }
                }
            }
        }
    }

    private static String ga(String id) {
        String[] parts = id.split(":");
        return parts[0] + ":" + parts[1];
    }

    private record Value(int line, String locator, String ga, String raw, boolean imported) {}

    private List<Value> values(String file) throws IOException {
        if (files.containsKey(file)) return files.get(file);
        Path pom = source.resolve(file).normalize();
        if (!pom.toRealPath().startsWith(source.toRealPath())) throw new IOException("External model");
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        var values = new ArrayList<Value>();
        var stack = new ArrayDeque<Tag>();
        try (var input = Files.newInputStream(pom)) {
            var xml = factory.createXMLStreamReader(input);
            while (xml.hasNext()) {
                switch (xml.next()) {
                    case XMLStreamConstants.START_ELEMENT ->
                            stack.push(new Tag(xml.getLocalName(), xml.getLocation().getLineNumber()));
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> stack.getFirst().text.append(xml.getText());
                    case XMLStreamConstants.END_ELEMENT -> {
                        var tag = stack.pop();
                        if (stack.isEmpty()) continue;
                        Tag container = stack.getFirst();
                        String text = tag.text.toString().strip();
                        switch (tag.name) {
                            case "id" -> container.id = text;
                            case "groupId" -> container.group = text;
                            case "artifactId" -> container.artifact = text;
                            case "scope" -> container.imported = text.equals("import");
                            case "version" -> container.version = tag;
                        }
                        if (container.name.equals("properties")) {
                            values.add(new Value(tag.line, locator(stack) + "/" + tag.name, "", safe(text), false));
                        } else if (tag.name.equals("plugin") && locator(stack).equals("project/build/plugins")) {
                            pluginValue(tag, values);
                        } else if (tag.name.equals("configuration") && container.name.equals("plugin")) {
                            container.toolchain = tag.toolchain;
                            container.target = tag.target;
                        } else if (tag.name.equals("jdkToolchain") && container.name.equals("configuration")) {
                            container.toolchain = tag.version;
                        } else if (container.name.equals("configuration") && (tag.name.equals("release")
                                || (tag.name.equals("target") && container.target == null))) {
                            container.target = tag;
                        } else if (tag.version != null && (tag.name.equals("dependency") || tag.name.equals("parent"))) {
                            String ga = tag.group + ":" + tag.artifact;
                            String key = tag.name.equals("parent") ? "parent" : "dependency[" + ga + "]";
                            values.add(new Value(tag.version.line, locator(stack) + "/" + key + "/version", ga,
                                    safe(tag.version.text.toString().strip()), tag.imported));
                        }
                    }
                    default -> { }
                }
            }
            xml.close();
        } catch (XMLStreamException e) {
            throw new IOException(e);
        }
        files.put(file, values);
        return values;
    }

    private static void pluginValue(Tag plugin, List<Value> values) {
        String group = plugin.group == null ? "org.apache.maven.plugins" : plugin.group;
        String key = group + ":" + plugin.artifact;
        if (key.equals(BOOT_PLUGIN) && plugin.version != null) {
            values.add(plugin.version.value(BOOT_VERSION));
        } else if (key.equals("org.apache.maven.plugins:maven-surefire-plugin") && plugin.toolchain != null) {
            values.add(plugin.toolchain.value(TEST_VERSION));
        } else if (key.equals("org.apache.maven.plugins:maven-compiler-plugin") && plugin.target != null) {
            values.add(plugin.target.value(COMPILER + plugin.target.name));
        }
    }

    private static String safe(String raw) {
        return raw.matches("[a-zA-Z0-9._+,$\\[\\](){}-]{1,160}") ? raw : "[redacted]";
    }

    private static String locator(Deque<Tag> stack) {
        var path = new StringJoiner("/");
        stack.descendingIterator().forEachRemaining(tag ->
                path.add(tag.name.equals("profile") ? "profile[" + tag.id + "]" : tag.name));
        return path.toString();
    }

    private static final class Tag {
        final String name;
        final int line;
        final StringBuilder text = new StringBuilder();
        String group, artifact, id;
        Tag version, target, toolchain;
        boolean imported;

        Tag(String name, int line) {
            this.name = name;
            this.line = line;
        }

        Value value(String locator) {
            return new Value(line, locator, "", safe(text.toString().strip()), false);
        }
    }
}
