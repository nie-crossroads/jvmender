package dev.jvmender.engine;

import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Plan.Change;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import java.io.StringReader;
import java.util.*;
import java.util.regex.Pattern;

import static dev.jvmender.engine.MigrationEngine.*;
import static javax.xml.stream.XMLStreamConstants.*;

/** Resolve the same structural path as the Maven analyzer, then splice only a plain scalar value. */
final class PomEditor {
    private static final String PLUGIN = "project/build/plugins/plugin[";
    private static final String COMPILER = PLUGIN + "org.apache.maven.plugins:maven-compiler-plugin]/configuration/";
    private static final String PROJECT = "project/(?:profiles/profile\\[[\\w.+-]+]/)?";
    private static final String DEPENDENCY = "dependencies/dependency\\[[\\w.-]+:[\\w.-]+]/version";

    private PomEditor() {}

    static List<Edit> edits(String source, List<Change> changes) throws Failure {
        int bom = source.startsWith("\uFEFF") ? 1 : 0;
        var starts = new ArrayList<Integer>();
        starts.add(bom);
        Pattern.compile("\r\n|\r|\n").matcher(source).results().forEach(m -> starts.add(m.end()));
        Tag root = parse(source.substring(bom));
        var edits = new ArrayList<Edit>();
        for (var change : changes) {
            require(change.after().matches("[0-9][\\w.+-]{0,127}"));
            String path = change.locator();
            String[] segments = path.split("/", -1);
            require(root.name.equals(segments[0]));
            Tag parent = root;
            for (int i = 1; i < segments.length - 1; i++) {
                parent = parent.child(segments[i]);
            }
            require(supported(change.kind(), path, parent));
            Tag leaf = parent.child(segments[segments.length - 1]);
            require(leaf.line == change.line() && leaf.children.isEmpty());
            // StAX reports the position immediately after the opening tag, in decoded characters.
            int offset = starts.get(leaf.line - 1) + leaf.column - 1;
            int end = source.indexOf('<', offset);
            require(offset > 0 && end >= offset && source.charAt(offset - 1) == '>' && source.startsWith("</", end));
            String content = source.substring(offset, end);
            String value = content.strip();
            require(value.equals(leaf.text()) && (value.equals(change.before()) || value.equals(change.after())));
            edits.add(new Edit(offset + content.indexOf(value), value, change.after()));
        }
        return edits;
    }

    private static boolean supported(String kind, String path, Tag parent) throws Failure {
        return switch (kind) {
            case "property" -> path.matches(PROJECT + "properties/[\\w.-]+");
            case "direct" -> path.matches(PROJECT + DEPENDENCY);
            case "management" -> path.matches(PROJECT + "dependencyManagement/" + DEPENDENCY);
            case "parent" -> path.matches(PROJECT + "(?:dependencyManagement/)?" + DEPENDENCY);
            case "import" -> path.matches(PROJECT + "dependencyManagement/" + DEPENDENCY)
                    && parent.value("type").equals("pom") && parent.value("scope").equals("import");
            case "parentReference" -> path.equals("project/parent/version");
            case "bootParent" -> path.equals("project/parent/version")
                    && parent.coordinate().equals("org.springframework.boot:spring-boot-starter-parent");
            case "bootPlugin" -> path.equals(PLUGIN + "org.springframework.boot:spring-boot-maven-plugin]/version");
            case "javaTarget" -> path.matches(PROJECT + "properties/(java\\.version|maven\\.compiler\\.(release|target))")
                    || path.equals(COMPILER + "release") || path.equals(COMPILER + "target");
            case "testJdk" -> path.equals(PLUGIN + "org.apache.maven.plugins:maven-surefire-plugin]/configuration/jdkToolchain/version");
            default -> false;
        };
    }

    private record Tag(String name, int line, int column, StringBuilder content, List<Tag> children) {
        String text() {
            return content.toString().strip();
        }

        String value(String key) throws Failure {
            var matches = children.stream().filter(c -> c.name.equals(key)).toList();
            require(matches.size() <= 1);
            return matches.isEmpty() ? "" : matches.getFirst().text();
        }

        String coordinate() throws Failure {
            String group = value("groupId");
            if (name.equals("plugin") && group.isEmpty()) group = "org.apache.maven.plugins";
            return group + ":" + value("artifactId");
        }

        Tag child(String segment) throws Failure {
            Tag match = null;
            for (var child : children) {
                String key = switch (child.name) {
                    case "profile" -> "profile[" + child.value("id") + "]";
                    case "dependency", "plugin" -> child.name + "[" + child.coordinate() + "]";
                    default -> child.name;
                };
                if (segment.equals(key)) {
                    require(match == null);
                    match = child;
                }
            }
            require(match != null);
            return match;
        }
    }

    private static Tag parse(String source) throws Failure {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        var stack = new ArrayDeque<Tag>();
        Tag root = null;
        try {
            var xml = factory.createXMLStreamReader(new StringReader(source));
            while (xml.hasNext()) {
                switch (xml.next()) {
                    case DTD -> require(false);
                    case START_ELEMENT -> {
                        var pos = xml.getLocation();
                        var tag = new Tag(xml.getLocalName(), pos.getLineNumber(), pos.getColumnNumber(),
                                new StringBuilder(), new ArrayList<>());
                        if (stack.isEmpty()) root = tag;
                        else stack.getFirst().children.add(tag);
                        stack.push(tag);
                    }
                    case CHARACTERS, CDATA -> {
                        if (!stack.isEmpty()) stack.getFirst().content.append(xml.getText());
                    }
                    case END_ELEMENT -> stack.pop();
                }
            }
            xml.close();
        } catch (XMLStreamException e) {
            throw new Failure("REWRITE_MISMATCH", ".", "POM 无法按安全 XML 规则读取。");
        }
        require(root != null);
        return root;
    }
}
