package dev.jvmender.runner;

import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.SourceFiles;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Collect only executed test identities, outcomes and JVM versions. Do not relay logs or properties. */
final class TestReports {
    private static final Set<String> REPORT_DIRS = Set.of("surefire-reports", "failsafe-reports");
    static final String PROBE_EVIDENCE = "GET /probe 200 GET no-db";
    private static final String PROBE_MARKER = "jvmender-probe " + PROBE_EVIDENCE;
    final List<String> passed = new ArrayList<>();
    final Set<String> jdks = new TreeSet<>();
    int skipped;
    int failures;
    int errors;
    String probe;
    String failedModule;

    private TestReports(boolean smoke) {
        probe = smoke ? "missing" : "not_requested";
    }

    static List<Path> files(Path root) throws IOException, Failure {
        // Do not count XML from classpath resources, copied examples or arbitrary project files.
        try (var walk = Files.walk(root)) {
            var files = walk.filter(file -> {
                Path relative = root.relativize(file);
                int n = relative.getNameCount();
                return n >= 3 && relative.getName(n - 3).toString().equals("target")
                        && REPORT_DIRS.contains(relative.getName(n - 2).toString())
                        && file.getFileName().toString().matches("TEST-.*\\.xml");
            }).sorted().toList();
            for (Path file : files) {
                Path module = file.getParent().getParent().getParent();
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(module.resolve("pom.xml"), LinkOption.NOFOLLOW_LINKS)
                        || !file.toRealPath().startsWith(root.toRealPath())) throw invalid(".");
                for (Path part : root.relativize(module)) {
                    if ("target".equals(part.toString())) throw invalid(".");
                }
            }
            return files;
        }
    }

    static TestReports read(Path root, boolean smoke) throws IOException, Failure {
        var result = new TestReports(smoke);
        for (Path file : files(root)) {
            Path directory = file.getParent().getParent().getParent();
            String module = root.equals(directory) ? "." : root.relativize(directory).toString().replace('\\', '/');
            result.add(module, file);
        }
        return result;
    }

    private void add(String module, Path file) throws Failure, IOException {
        Element suite;
        try {
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            suite = parser.parse(file.toFile()).getDocumentElement();
        } catch (ParserConfigurationException | SAXException e) {
            throw invalid(module);
        }
        if (!"testsuite".equals(suite.getTagName())) throw invalid(module);
        var cases = children(suite, "testcase");
        int previousSkipped = skipped, previousFailures = failures, previousErrors = errors;
        for (var test : cases) {
            var name = test.getAttribute("name");
            var type = test.getAttribute("classname");
            // With JUnit Platform 1.7 Surefire writes the method display name as "classname".
            // Retain the suite's real class so the same test remains comparable on newer providers.
            if (type.equals(name + "()")) type = suite.getAttribute("name");
            if (type.isBlank() || name.isBlank()) throw invalid(module);
            boolean skip = !children(test, "skipped").isEmpty();
            boolean fail = !children(test, "failure").isEmpty();
            boolean error = !children(test, "error").isEmpty();
            if (!children(test, "flakyFailure").isEmpty() || !children(test, "flakyError").isEmpty()) throw invalid(module);
            if (skip) skipped++;
            else if (fail) failures++;
            else if (error) errors++;
            else passed.add(module + "#" + hash(file.getParent().getFileName() + "\0" + type + "\0" + name));
            if ((fail || error) && failedModule == null) failedModule = module;

            // The fixture emits this marker only after starting its server and checking both status and body.
            if (!"not_requested".equals(probe) && ".".equals(module) && "fixture.LegacyApplicationTest".equals(type)
                    && "probeRespondsWithoutDatabase".equals(name)) {
                if (!"missing".equals(probe)) throw invalid(module);
                boolean confirmed = children(test, "system-out").stream()
                        .flatMap(e -> e.getTextContent().lines()).anyMatch(PROBE_MARKER::equals);
                probe = !skip && !fail && !error && confirmed ? "passed" : "failed";
            }
        }
        if (!count(suite, "tests", cases.size()) || !count(suite, "skipped", skipped - previousSkipped)
                || !count(suite, "failures", failures - previousFailures) || !count(suite, "errors", errors - previousErrors)) {
            throw invalid(module);
        }
        if (cases.size() > skipped - previousSkipped) {
            var versions = children(suite, "properties").stream().flatMap(e -> children(e, "property").stream())
                    .filter(e -> "java.version".equals(e.getAttribute("name"))).map(e -> e.getAttribute("value")).toList();
            jdks.add(versions.size() == 1 && versions.getFirst().matches("[0-9][\\w.+-]{0,63}")
                    ? versions.getFirst() : "unknown");
        }
    }

    private static boolean count(Element suite, String name, int expected) {
        return Integer.toString(expected).equals(suite.getAttribute(name));
    }

    private static Failure invalid(String module) {
        return new Failure("TEST_REPORT_INVALID", module, "测试报告不完整、计数不一致或格式不受支持，请人工复核。");
    }

    private static List<Element> children(Element parent, String name) {
        var result = new ArrayList<Element>();
        for (var child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element e && name.equals(e.getTagName())) result.add(e);
        }
        return result;
    }

    private static String hash(String name) {
        return SourceFiles.sha256(name.getBytes(StandardCharsets.UTF_8));
    }
}
