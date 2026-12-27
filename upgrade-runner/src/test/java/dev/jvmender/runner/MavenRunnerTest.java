package dev.jvmender.runner;

import dev.jvmender.core.Analysis;
import dev.jvmender.core.ChildProcess;
import dev.jvmender.core.Execution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MavenRunnerTest {
    private static final String MARKER = "jvmender-probe GET /probe 200 GET no-db";
    private static final String PROBE = """
            <testcase classname="fixture.LegacyApplicationTest" name="probeRespondsWithoutDatabase">
              <system-out>Spring started
            %s
            </system-out></testcase>
            """;
    private static final String SUITE = """
            <testsuite tests="%d" skipped="%d" failures="%d" errors="%d">
              <properties><property name="java.version" value="%s"/>
              <property name="secret" value="FAKE_MARKER"/></properties>
              %s
            </testsuite>
            """;
    @TempDir Path root;

    @Test
    void collectsRealExecutionsAcrossModulesAndHidesLogsParametersAndProperties() throws Exception {
        String test = "<testcase classname='Sample' name='test(FAKE_MARKER)'/>";
        report("api", "surefire", SUITE.formatted(3, 1, 0, 0, "17.0.1",
                test + test + "<testcase classname='Sample' name='skip'><skipped/></testcase>"));
        report("worker", "failsafe", SUITE.formatted(1, 0, 0, 0, "1.8.0_222", test));
        var build = summarize(0, "FAKE_MARKER", false);
        assertEquals(3, build.tests());
        assertEquals(1, build.skipped());
        assertEquals(3, build.passedTests().size());
        assertEquals(build.passedTests().getFirst(), build.passedTests().get(1));
        assertTrue(build.passedTests().getFirst().matches("api#[0-9a-f]{64}"));
        assertTrue(build.passedTests().getLast().startsWith("worker#"));
        assertEquals(List.of("1.8.0_222", "17.0.1"), build.testJdks());
        assertEquals("not_requested", build.probe());
        assertNull(build.failure());
        assertFalse(build.toString().contains("FAKE_MARKER"));
    }

    @Test
    void ignoresNeitherFailedTestsNorErrorsEvenWithMavenExitZero() throws Exception {
        report("sub", "surefire", SUITE.formatted(2, 0, 1, 1, "25",
                "<testcase classname='T' name='a'><failure>FAKE_MARKER</failure></testcase>"
                + "<testcase classname='T' name='b'><error/></testcase>"));
        var build = summarize(0, "FAKE_MARKER", true);
        assertEquals(0, build.exit());
        assertEquals("TEST_FAILED", build.failure());
        assertEquals("sub", build.module());
        assertEquals(2, build.tests());
        assertEquals(1, build.failures());
        assertEquals(1, build.errors());
        assertTrue(build.passedTests().isEmpty());
        assertFalse(build.toString().contains("FAKE_MARKER"));
    }

    @Test
    void probeRequiresTheExpectedTestAndItsOwnHttpConfirmation() throws Exception {
        assertEquals("missing", summarize(0, MARKER, true).probe());
        Path xml = report("", "surefire", SUITE.formatted(1, 0, 0, 0, "17", PROBE.formatted("")));
        assertEquals("failed", summarize(0, MARKER, true).probe());
        Files.writeString(xml, SUITE.formatted(1, 0, 0, 0, "17", PROBE.formatted(MARKER)));
        var current = summarize(0, "Deprecated use of FAKE_MARKER", true);
        assertEquals("passed", current.probe());
        assertEquals(1, current.deprecationLines());
        assertFalse(current.toString().contains("FAKE_MARKER"));
        assertEquals("GET /probe 200 GET no-db", current.probeEvidence());
        Files.writeString(xml, SUITE.formatted(1, 0, 0, 0, "1.8.0_221",
                PROBE.formatted(MARKER).replace("fixture.LegacyApplicationTest", "probeRespondsWithoutDatabase()"))
                .replace("<testsuite ", "<testsuite name=\"fixture.LegacyApplicationTest\" "));
        var legacy = summarize(0, "", true);
        assertEquals("passed", legacy.probe());
        assertEquals(current.passedTests(), legacy.passedTests());
        Files.writeString(xml, SUITE.formatted(1, 0, 1, 0, "17",
                PROBE.formatted(MARKER).replace("</testcase>", "<failure/></testcase>")));
        assertEquals("failed", summarize(1, "", true).probe());
    }

    @Test
    void rejectsStaleExternalAndInconsistentReports() throws Exception {
        var xml = report("", "surefire", "<!DOCTYPE report SYSTEM 'file:///not-read'><testsuite/>");
        var request = new Analysis.Request(".", null, List.of(), Path.of(System.getProperty("java.home")), true);
        assertEquals("TEST_REPORT_STALE", assertThrows(Analysis.Failure.class, () ->
                new MavenRunner().build(root, request, Duration.ofSeconds(1), false)).code);
        assertEquals("TEST_REPORT_INVALID",
                assertThrows(Analysis.Failure.class, () -> summarize(0, "", false)).code);
        Files.writeString(xml, SUITE.formatted(2, 0, 0, 0, "17", PROBE.formatted(MARKER)));
        assertEquals("TEST_REPORT_INVALID",
                assertThrows(Analysis.Failure.class, () -> summarize(0, "", false)).code);
    }

    @Test
    void absenceIsZeroAndCompilationAndResolutionAreDistinct() throws Exception {
        var build = summarize(0, "Tests run: 999", false);
        assertEquals(0, build.tests());
        var failed = summarize(1, "Failed to execute goal ... on project api: Compilation failure", false);
        assertEquals("api", failed.module());
        assertEquals("COMPILATION_FAILED", failed.failure());
        assertEquals("DEPENDENCY_MISSING", summarize(1, "PluginResolutionException", false).failure());
        assertEquals("MAVEN_FAILED", summarize(1, "FAKE_MARKER", false).failure());
    }

    private Execution.Build summarize(int exit, String output, boolean smoke) throws Exception {
        return MavenRunner.summarize(root, "mvn verify", new ChildProcess.Output(exit, output), smoke);
    }

    private Path report(String module, String type, String content) throws IOException {
        Path directory = Files.createDirectories(root.resolve(module).resolve("target/" + type + "-reports"));
        Files.writeString(root.resolve(module).resolve("pom.xml"), "<project/>");
        return Files.writeString(directory.resolve("TEST-suite.xml"), content);
    }
}
