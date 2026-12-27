package dev.jvmender.analyzer;

import dev.jvmender.core.Analysis;
import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Inventory;
import dev.jvmender.core.Inventory.*;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

final class ReportReader {
    private static final String UNKNOWN = "unknown";
    private static final Pattern JAVA_IMAGE = Pattern.compile(
            "(?i)^FROM\\s+((?:eclipse-temurin|amazoncorretto|openjdk|azul/zulu-openjdk):[0-9][\\w.+_-]*)(?:\\s+AS\\s+\\S+)?$");
    private final Path source;

    ReportReader(Path source) {
        this.source = source;
    }

    Analysis.Result read(Path report, Analysis.Request request) throws IOException, Failure {
        Element inventory;
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            inventory = factory.newDocumentBuilder().parse(report.toFile()).getDocumentElement();
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException(e);
        }
        var build = new BuildContext(inventory.getAttribute("maven"), inventory.getAttribute("jdk"),
                inventory.getAttribute("vendor"), request.offline());
        var modules = new ArrayList<Inventory.Module>();
        var components = new ArrayList<Component>();
        Set<String> active = new HashSet<>();
        for (Element module : children(inventory, "module")) {
            String path = module.getAttribute("path");
            if (!source.resolve(path).normalize().startsWith(source)) throw new IOException("External module");
            if (module.hasAttribute("missing")) {
                String missing = module.getAttribute("missing");
                throw new Failure("DEPENDENCY_MISSING", path, "无法解析依赖 " +
                        (missing.matches("[\\w.+:-]+") ? missing : "[redacted]") + "，请检查仓库访问权限与本地缓存。");
            }
            var profiles = Arrays.stream(module.getAttribute("profiles").split(",")).filter(s -> !s.isBlank()).toList();
            active.addAll(profiles);
            modules.add(toolchain(module, path, profiles));
            var graph = new Graph(path, new Declarations(source, module));
            graph.index(module);
            graph.walk(module, List.of(), List.of());
            components.addAll(graph.components());
        }
        if (modules.isEmpty()) throw new Failure("EMPTY_REACTOR", ".", "没有读取到 Maven 模块。");
        for (String profile : request.profiles()) {
            if (!active.contains(profile)) throw new Failure("PROFILE_MISSING", ".", "未激活指定的 profile " + profile);
        }
        modules.sort(Comparator.comparing(Inventory.Module::path));
        components.sort(Comparator.comparing(Component::module).thenComparing(Component::artifact));
        return new Analysis.Result(build, List.copyOf(modules), List.copyOf(components));
    }

    private Inventory.Module toolchain(Element module, String path, List<String> profiles) throws IOException {
        String runtime = UNKNOWN;
        Path docker = source.resolve(path).resolve("Dockerfile");
        if (Files.isRegularFile(docker) && docker.toRealPath().startsWith(source.toRealPath())) {
            for (String line : Files.readAllLines(docker)) {
                if (!line.strip().matches("(?i)FROM\\s+.*")) continue;
                var image = JAVA_IMAGE.matcher(line.strip());
                runtime = image.matches() ? image.group(1) : UNKNOWN;
            }
        }
        String test = module.hasAttribute("customJvm") ? UNKNOWN : version(module, "test");
        return new Inventory.Module(path, module.getAttribute("id"), profiles, version(module, "compile"),
                test, test.equals(UNKNOWN) ? UNKNOWN : "surefire.jdkToolchain.version",
                runtime, runtime.equals(UNKNOWN) ? UNKNOWN : "Dockerfile:FROM");
    }

    private static String version(Element module, String key) {
        String value = module.getAttribute(key);
        return value.matches("[0-9][\\w.+-]*") ? value : UNKNOWN;
    }

    static List<Element> children(Element parent, String name) {
        var matches = new ArrayList<Element>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element e && name.equals(e.getTagName())) matches.add(e);
        }
        return matches;
    }

    /** Aether retains losers as leaves. Only duplicate winners can extend a second selected path. */
    private static final class Graph {
        private final String module;
        private final Declarations declarations;
        private final Map<String, Selected> selected = new TreeMap<>();

        Graph(String module, Declarations declarations) {
            this.module = module;
            this.declarations = declarations;
        }

        void index(Element parent) throws Failure {
            for (Element node : children(parent, "dependency")) {
                if (node.hasAttribute("winner")) continue;
                String id = node.getAttribute("id");
                if (!id.matches("[\\w.+-]+(:[\\w.+-]+){2,3}") || !node.getAttribute("version").matches("[\\w.+-]+")) {
                    throw new Failure("INVALID_COORDINATE", module, "存在无法安全记录的依赖坐标。");
                }
                selected.put(id, new Selected(node));
                index(node);
            }
        }

        void walk(Element parent, List<String> prefix, List<Declaration> upstream) throws IOException, Failure {
            for (Element node : children(parent, "dependency")) {
                String id = node.getAttribute("id");
                Selected item = selected.get(id);
                if (item == null) throw new Failure("INCOMPLETE_GRAPH", module, "依赖树缺失仲裁结果。");
                String version = item.node.getAttribute("version");
                String step = id + ":" + version;
                if (node.hasAttribute("winner")) {
                    String requested = node.getAttribute("version");
                    boolean duplicate = version.equals(requested);
                    if (!version.equals(node.getAttribute("winner")) || !requested.matches("[\\w.+-]+")) {
                        throw new Failure("INCOMPLETE_GRAPH", module, "无法核对依赖仲裁结果。");
                    }
                    item.omitted.add(new Omission(append(prefix, id + ":" + requested), requested,
                            duplicate ? "duplicate" : "conflict"));
                    if (!duplicate || prefix.contains(step)) continue;
                }
                var path = append(prefix, step);
                if (!item.paths.add(path)) continue;
                if (prefix.isEmpty()) item.direct = true;
                if (item.controls == null) item.controls = declarations.find(item.node);
                if (item.controls.isEmpty() && !prefix.isEmpty()) {
                    item.upstream.add(new Declaration("upstream", null, prefix.getFirst(),
                            "dependencies", 0, null));
                    item.upstream.addAll(upstream);
                }
                String before = node.getAttribute("before");
                if (before.matches("[\\w.+-]+") && !version.equals(before)) {
                    item.omitted.add(new Omission(append(prefix, id + ":" + before), before, "managed"));
                }
                walk(item.node, path, prefix.isEmpty() ? item.controls : upstream);
            }
        }

        private static List<String> append(List<String> prefix, String step) {
            var path = new ArrayList<>(prefix);
            path.add(step);
            return List.copyOf(path);
        }

        List<Component> components() throws Failure {
            var result = new ArrayList<Component>();
            for (var entry : selected.entrySet()) {
                Selected c = entry.getValue();
                if (c.paths.isEmpty()) throw new Failure("INCOMPLETE_GRAPH", module, "无法还原入选依赖路径。");
                if (c.direct && c.controls.isEmpty()) {
                    throw new Failure("VERSION_SOURCE_MISSING", module, "缺少直接依赖的版本声明位置 " + entry.getKey());
                }
                var controls = c.controls.isEmpty() ? List.copyOf(c.upstream) : c.controls;
                result.add(new Component(module, entry.getKey(), c.node.getAttribute("version"),
                        c.node.getAttribute("scope"), c.direct, List.copyOf(c.paths), controls, List.copyOf(c.omitted)));
            }
            return result;
        }
    }

    private static final class Selected {
        final Element node;
        final Set<List<String>> paths = new LinkedHashSet<>();
        final Set<Declaration> upstream = new LinkedHashSet<>();
        final List<Omission> omitted = new ArrayList<>();
        List<Declaration> controls;
        boolean direct;

        Selected(Element node) {
            this.node = node;
        }
    }
}
