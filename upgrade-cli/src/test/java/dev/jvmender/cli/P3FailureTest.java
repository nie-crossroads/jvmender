package dev.jvmender.cli;

import dev.jvmender.core.Inventory;
import dev.jvmender.core.Plan;
import dev.jvmender.core.SourceFiles;
import dev.jvmender.core.Validation;
import dev.jvmender.planner.PlanDigests;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Each D variant starts from a fresh copy of A, with one fault injected before analysis. */
@TestMethodOrder(MethodOrderer.MethodName.class)
class P3FailureTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Path EVIDENCE = Path.of("target/p3");
    private static final String INPUTS = "src/test/resources/planning/";
    private static final List<String> SNAPSHOTS = List.of("--candidates", INPUTS + "candidates.json",
            "--policy", INPUTS + "policy.json");
    @TempDir Path temp;
    private Path project;
    private Path test;

    @BeforeEach
    void copyFixture() throws Exception {
        project = temp.resolve("trusted project");
        SourceFiles.copySource(Path.of("src/test/resources/fixtures/A"), project);
        test = project.resolve("src/test/java/fixture/AnnotationsTest.java");
    }

    @Test
    void p33RejectsChangedSourceProfilesAndTamperedPlansBeforeWriting() throws Exception {
        var plan = plan("3.3-original");
        String original = Files.readString(test);
        Files.writeString(test, original + "\n// FAKE_MARKER\n");
        var source = stale("3.3-source", plan, "content");
        assertNotEquals(plan.inputs().source().contentSha256(), source.source().contentSha256());
        Files.writeString(test, original);
        stale("3.3-profile", plan, "profiles", "--profile", "prod");

        var document = JSON.readTree(JSON.writeValueAsBytes(plan));
        ((ObjectNode) document.at("/steps/0/changes/0")).put("after", "1.0.2");
        var altered = JSON.treeToValue(document, Plan.class);
        save("3.3-plan-input", altered);
        stale("3.3-plan", altered, "planDigest");
        // Recomputing the digest and ID cannot bypass replay against the original decision inputs.
        var resealed = altered.withDigest(PlanDigests.planDigest(altered));
        assertNotEquals(plan.planDigest(), resealed.planDigest());
        save("3.3-resealed-input", resealed);
        stale("3.3-resealed", resealed, "replay");
    }

    @Test
    void p33ChangedSnapshotsAndExecutionSettingsCannotReuseTheDecision() throws Exception {
        Plan plan = plan("3.3-inputs");
        var input = Files.write(temp.resolve("plan.json"), JSON.writeValueAsBytes(plan));
        for (String field : List.of("policy", "candidates", "offline")) {
            var args = command("apply");
            var output = temp.resolve(field);
            args.addAll(List.of("--plan", input.toString(), "--output", output.toString()));
            args.addAll(SNAPSHOTS);
            if (field.equals("offline")) {
                if (!args.remove("--offline")) args.add("--offline");
            } else {
                var json = (ObjectNode) JSON.readTree(Files.readAllBytes(Path.of(INPUTS + field + ".json")));
                var file = Files.write(temp.resolve(field + ".json"), JSON.writeValueAsBytes(json.put("version", "changed")));
                args.set(args.indexOf("--" + field) + 1, file.toString());
            }
            var report = invoke(args, 3, Validation.class);
            assertEquals("PLAN_STALE", report.error().code());
            assertEquals(field, report.mismatches().getFirst().field());
            assertTrue(report.stages().isEmpty());
            assertNull(report.source());
            assertNull(report.patchRef());
            save("3.3-" + field, report);
        }
        assertEquals(plan.inputs().source().contentSha256(), SourceFiles.digest(project));
    }

    @Test
    void p33RejectsEvidenceDestinationInsideTheSourceTree() throws Exception {
        var plan = plan("3.3-output");
        var output = project.resolve("diagnostics");
        var report = apply("3.3-output", plan, output, 2, "INVALID_REQUEST");
        assertEquals("failed", report.status());
        assertTrue(Files.notExists(output));
    }

    private Validation stale(String name, Plan plan, String field, String... options) throws Exception {
        var report = apply(name, plan, temp.resolve(name), 3, "PLAN_STALE", options);
        assertEquals("preflight", report.error().stage());
        assertEquals("failed", report.checks().getFirst().status());
        assertTrue(report.error().message().contains("重新"));
        var mismatch = report.mismatches().stream().filter(m -> m.field().equals(field)).findFirst().orElseThrow();
        assertTrue(mismatch.expectedDigest().matches("[0-9a-f]{64}"));
        assertTrue(mismatch.actualDigest().matches("[0-9a-f]{64}"));
        assertNotEquals(mismatch.expectedDigest(), mismatch.actualDigest());
        assertTrue(report.stages().stream().allMatch(s -> s.build() == null && s.diffRef() == null));
        return report;
    }

    @Test
    void p34BaselineTestFailureRequiresReviewWithoutRewriting() throws Exception {
        replaceTestBody("assertTrue(false, \"FAKE_MARKER\");");
        var stage = baselineFailure("3.4-baseline", 3, "BASELINE_FAILED");
        assertEquals("TEST_FAILED", stage.build().failure());
        assertNotEquals(0, stage.build().exit());
        assertEquals(1, stage.build().failures());
    }

    @Test
    void p34MigrationRegressionStopsWithOnlyADiagnosticStepDiff() throws Exception {
        replaceTestBody("""
                String jar = Nullable.class.getProtectionDomain().getCodeSource().getLocation().getPath();
                assertTrue(jar.endsWith("jspecify-1.0.0.jar"), "FAKE_MARKER");
                """);
        String name = "3.4-migration";
        var report = apply(name, plan(name), temp.resolve(name), 5, "MIGRATION_FAILED");
        assertEquals("dependency", report.error().stage());
        assertEquals(2, report.stages().size());
        var baseline = report.stages().getFirst();
        assertEquals("passed", baseline.status());
        assertEquals(0, baseline.build().exit());
        assertEquals(1, baseline.build().tests());
        var failed = report.stages().getLast();
        assertEquals("failed", failed.status());
        assertEquals("TEST_FAILED", failed.build().failure());
        assertEquals(1, failed.build().failures());
        assertNotEquals(0, failed.build().exit());
        assertTrue(failed.inventory().resolvedVersions().stream().anyMatch(c ->
                c.artifact().equals("org.jspecify:jspecify:jar") && c.version().equals("1.0.1")));
        assertEquals("step-1.patch", failed.diffRef());
        byte[] diff = Files.readAllBytes(temp.resolve(name).resolve(failed.diffRef()));
        assertTrue(diff.length > 0);
        assertFalse(new String(diff, UTF_8).contains("FAKE_MARKER"));
        assertEquals(failed.diffDigest(), SourceFiles.sha256(diff));
        Files.write(EVIDENCE.resolve(name + "-step-1.patch"), diff);
    }

    @Test
    void p34TimeoutStopsBothMavenAndTheForkedTestJvm() throws Exception {
        Path witness = temp.resolve("processes.txt");
        replaceTestBody("""
                var fork = ProcessHandle.current();
                java.nio.file.Files.writeString(java.nio.file.Path.of(java.net.URI.create("%s")),
                        fork.parent().orElseThrow().pid() + " " + fork.pid());
                Thread.sleep(120_000);
                """.formatted(witness.toUri().toASCIIString()));
        var stage = baselineFailure("3.4-timeout", 4, "PROCESS_TIMEOUT", "--timeout-seconds", "10");
        assertNull(stage.build());
        assertTrue(Files.isRegularFile(witness), "超时前必须已经进入测试 JVM");
        var ids = Arrays.stream(Files.readString(witness).split(" ")).map(Long::valueOf).distinct().toList();
        assertEquals(2, ids.size());
        for (long id : ids) assertFalse(ProcessHandle.of(id).map(ProcessHandle::isAlive).orElse(false));
        save("3.4-timeout-processes", Map.of("timeoutSeconds", 10, "observedProcesses", ids.size(),
                "mavenStopped", true, "testJvmStopped", true));
    }

    @Test
    void p34ZeroTestsRequireReviewEvenWhenMavenSucceeds() throws Exception {
        Files.writeString(test, Files.readString(test).replace("@Test", ""));
        var stage = baselineFailure("3.4-zero", 3, "NO_TESTS");
        assertEquals(0, stage.build().exit());
        assertEquals(0, stage.build().tests());
        assertEquals(0, stage.build().skipped());
    }

    private Validation.Stage baselineFailure(String name, int exit, String code, String... options) throws Exception {
        var report = apply(name, plan(name), temp.resolve(name), exit, code, options);
        assertEquals("baseline", report.error().stage());
        assertEquals(1, report.stages().size());
        var stage = report.stages().getFirst();
        assertEquals("baseline", stage.id());
        assertEquals("failed", stage.status());
        assertNull(stage.diffRef());
        assertNotNull(stage.inventory());
        return stage;
    }

    private void replaceTestBody(String body) throws Exception {
        String assertion = "assertTrue(Nullable.class.isAnnotation());";
        String fixture = Files.readString(test);
        assertTrue(fixture.contains(assertion));
        Files.writeString(test, fixture.replace("nullableIsAnAnnotation() {", "nullableIsAnAnnotation() throws Exception {")
                .replace(assertion, body));
    }

    private Plan plan(String name) throws Exception {
        var inventory = invoke(command("analyze"), 0, Inventory.class);
        assertEquals("analyzed", inventory.status());
        assertEquals(SourceFiles.digest(project), inventory.source().contentSha256());
        var input = temp.resolve("inventory.json");
        Files.write(input, JSON.writeValueAsBytes(inventory));
        var args = new ArrayList<>(List.of("plan", "--inventory", input.toString(),
                "--dependency", "org.jspecify:jspecify:1.0.1"));
        args.addAll(SNAPSHOTS);
        var plan = invoke(args, 0, Plan.class);
        assertEquals("planned", plan.status());
        assertEquals(List.of("pom.xml"), plan.files());
        save(name + "-plan", plan);
        return plan;
    }

    private List<String> command(String name) {
        var args = new ArrayList<>(List.of(name, "--repo", project.toString()));
        if ("offline=true".equals(System.getProperty("fixtures.mode"))) args.add("--offline");
        return args;
    }

    private Validation apply(String name, Plan plan, Path output, int exit, String code, String... options) throws Exception {
        var input = Files.write(temp.resolve("plan.json"), JSON.writeValueAsBytes(plan));
        var args = command("apply");
        args.addAll(List.of("--plan", input.toString(), "--output", output.toString()));
        args.addAll(SNAPSHOTS);
        args.addAll(List.of(options));
        String before = SourceFiles.digest(project);
        var report = invoke(args, exit, Validation.class);
        String after = SourceFiles.digest(project);
        assertEquals(before, after);
        assertTrue(Files.notExists(project.resolve("target")));
        assertEquals(exit == 3 ? "review" : "failed", report.status());
        assertEquals(code, report.error().code());
        assertEquals(exit == 4, report.error().retryable());
        assertNull(report.patchRef());
        assertNull(report.patchDigest());
        assertTrue(Files.notExists(output.resolve("upgrade.patch")));
        if (exit != 2) {
            assertEquals(plan.planDigest(), report.planDigest());
            assertEquals(report, JSON.readValue(Files.readString(output.resolve("validation.json")), Validation.class));
            try (var files = Files.list(output)) {
                var expected = code.equals("MIGRATION_FAILED") ? List.of("step-1.patch", "validation.json")
                        : List.of("validation.json");
                assertEquals(expected, files.map(p -> p.getFileName().toString()).sorted().toList());
            }
        }
        save(name, report);
        save(name + "-workspace", Map.of("before", before, "after", after, "exit", exit,
                "status", report.status(), "error", code, "deliveredPatches", 0));
        return report;
    }

    private <T> T invoke(List<String> args, int expected, Class<T> type) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int exit = Jvmender.run(args.toArray(String[]::new), new PrintStream(stdout, true, UTF_8),
                new PrintStream(stderr, true, UTF_8));
        String json = stdout.toString(UTF_8);
        String diagnostic = stderr.toString(UTF_8);
        assertFalse((json + diagnostic).contains("FAKE_MARKER"));
        assertFalse(json.contains(temp.getFileName().toString()));
        assertFalse(diagnostic.isBlank());
        assertEquals(expected, exit, diagnostic);
        assertEquals(1, json.lines().count());
        return JSON.readValue(json, type);
    }

    private static void save(String name, Object value) throws Exception {
        Files.createDirectories(EVIDENCE);
        Files.write(EVIDENCE.resolve(name + ".json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(value));
    }
}
