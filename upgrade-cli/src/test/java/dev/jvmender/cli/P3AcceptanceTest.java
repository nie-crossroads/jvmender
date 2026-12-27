package dev.jvmender.cli;

import dev.jvmender.core.*;
import dev.jvmender.planner.PlanDigests;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.*;
import java.util.*;

import static dev.jvmender.cli.P1AcceptanceTest.git;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class P3AcceptanceTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Path SAMPLES = Path.of("src/test/resources/fixtures");
    private static final List<String> INPUTS = List.of("--candidates", "src/test/resources/planning/candidates.json",
            "--policy", "src/test/resources/planning/policy.json");
    @TempDir Path temp;

    @Test
    void p31PropertyOnlyAndNoChangeAfterReplay() throws Exception {
        var result = replay("3.1-A", "A", System.getProperty("java.home"),
                List.of("--dependency", "org.jspecify:jspecify:1.0.1"));
        assertEquals(List.of(new Validation.Delta(".", "org.jspecify:jspecify:jar", "1.0.0", "1.0.1")),
                result.stages().getLast().changes());
        onlyProperty("A", "annotations.version", "1.0.0", "1.0.1");
    }

    @Test
    void p31BomControlsAllReactorModulesWithoutChildOverrides() throws Exception {
        var result = replay("3.1-B", "B", jdk(17), List.of("--dependency", "org.junit:junit-bom:6.1.3"));
        onlyProperty("B", "junit.version", "6.0.3", "6.1.3");
        for (String module : List.of("api", "worker")) {
            assertEquals(-1, Files.mismatch(SAMPLES.resolve("B/" + module + "/pom.xml"),
                    temp.resolve("replay/" + module + "/pom.xml")));
        }
        var last = result.stages().getLast();
        assertEquals(3, last.inventory().modules().size());
        for (var m : last.inventory().modules()) {
            assertTrue(m.evidence().stream().anyMatch(d -> d.kind().equals("bomVersion")
                    && d.model().equals("org.junit:junit-bom") && d.raw().equals("6.1.3") && d.file().equals("pom.xml")));
        }
        assertEquals(List.of(new Validation.Delta("api", "org.junit.jupiter:junit-jupiter-api:jar", "6.0.3", "6.1.3"),
                new Validation.Delta("api", "org.junit.platform:junit-platform-commons:jar", "6.0.3", "6.1.3")), last.changes());
    }

    @Test
    void p32BootMigrationReplaysEachStepWithRealJvmsAndHttpProbe() throws Exception {
        var result = replay("3.2-C", "C", jdk(8), List.of("--spring-boot", "3.5.3", "--jdk", "17"));
        assertEquals(List.of("baseline", "boot-2.7", "jdk-17", "boot-3"),
                result.stages().stream().map(Validation.Stage::id).toList());
        for (int i = 0; i < 4; i++) {
            var stage = result.stages().get(i);
            var inventory = stage.inventory();
            String boot = List.of("2.5.15", "2.7.18", "2.7.18", "3.5.3").get(i);
            String prefix = i < 2 ? "1.8." : "17.";
            assertTrue(inventory.build().mavenJdk().startsWith(prefix));
            assertEquals(1, stage.build().testJdks().size());
            assertTrue(stage.build().testJdks().getFirst().startsWith(prefix));
            assertEquals("passed", stage.build().probe());
            assertEquals("GET /probe 200 GET no-db", stage.build().probeEvidence());
            assertTrue(inventory.resolvedVersions().stream().anyMatch(c ->
                    c.artifact().equals("org.springframework.boot:spring-boot:jar") && c.version().equals(boot)));
            var module = inventory.modules().getFirst();
            assertEquals(i < 2 ? "1.8" : "17", module.compileTarget());
            for (var kind : List.of("bootParent", "bootPlugin")) {
                assertTrue(module.evidence().stream().anyMatch(e -> e.kind().equals(kind) && e.raw().equals(boot)));
            }
        }
        var java = Files.readString(temp.resolve("replay/src/main/java/fixture/LegacyApplication.java"));
        assertTrue(java.contains("import jakarta.servlet.http.HttpServletRequest;"));
        assertTrue(java.contains("import javax.sql.DataSource;"));
        assertFalse(java.contains("javax.servlet") || java.contains("jakarta.sql"));
        assertEquals("server.max-http-request-header-size=16KB",
                Files.readString(temp.resolve("replay/src/main/resources/application.properties")).strip());
        assertTrue(Files.readString(temp.resolve("replay/Dockerfile")).startsWith("FROM eclipse-temurin:17-jre"));
    }

    private Validation replay(String id, String sample, String home, List<String> target) throws Exception {
        var original = SAMPLES.resolve(sample);
        String before = SourceFiles.digest(original);
        var evidence = Files.createDirectories(Path.of("target/p3", id));
        var output = temp.resolve("output");
        var run = apply(evidence, sample, original, home, target, output, false);
        assertEquals("verified", run.status());
        assertEquals("upgrade.patch", run.patchRef());
        assertEquals(before, run.source().contentSha256());
        assertEquals(before, SourceFiles.digest(original));
        var copy = temp.resolve("replay");
        var steps = temp.resolve("steps");
        SourceFiles.copySource(original, copy);
        SourceFiles.copySource(original, steps);
        replayPatch(copy, output, evidence, run.patchRef(), run.patchDigest());
        for (var step : run.stages()) {
            assertEquals("passed", step.status());
            assertEquals(0, step.build().exit());
            assertEquals(1, step.build().tests());
            assertEquals(0, step.build().skipped() + step.build().failures() + step.build().errors());
            assertEquals(run.stages().getFirst().build().passedTests(), step.build().passedTests());
            if (!step.id().equals("baseline")) replayPatch(steps, output, evidence, step.diffRef(), step.diffDigest());
            assertEquals(step.inventory().source().contentSha256(), SourceFiles.digest(steps));
        }
        assertEquals(SourceFiles.digest(copy), SourceFiles.digest(steps));
        String patched = SourceFiles.digest(copy);
        var repeat = apply(evidence, sample, copy, sample.equals("C") ? jdk(17) : home, target,
                temp.resolve("repeat"), true);
        assertEquals("no_change", repeat.status());
        assertNull(repeat.patchRef());
        assertNull(repeat.patchDigest());
        assertEquals(1, repeat.stages().size());
        assertEquals(1, repeat.stages().getFirst().build().tests());
        assertEquals(run.resolvedVersions(), repeat.resolvedVersions());
        assertEquals(patched, SourceFiles.digest(copy));
        try (var files = Files.list(temp.resolve("repeat"))) {
            assertEquals(List.of("validation.json"), files.map(f -> f.getFileName().toString()).toList());
        }
        assertEquals(before, SourceFiles.digest(original));
        Files.write(evidence.resolve("replay.json"), JSON.writeValueAsBytes(Map.of("before", before,
                "after", SourceFiles.digest(original), "replayed", patched, "stepReplay", SourceFiles.digest(steps),
                "repeat", repeat.status(), "repeatPatchCount", 0)));
        return run;
    }

    private static void replayPatch(Path root, Path output, Path evidence, String ref, String hash) throws Exception {
        Path patch = output.resolve(ref);
        assertEquals(hash, SourceFiles.sha256(Files.readAllBytes(patch)));
        git(root, "apply", "--check", patch.toString());
        git(root, "apply", patch.toString());
        Files.copy(patch, evidence.resolve(ref), StandardCopyOption.REPLACE_EXISTING);
    }

    private Validation apply(Path evidence, String sample, Path project, String home, List<String> target,
                             Path output, boolean repeat) throws Exception {
        var source = new ArrayList<>(List.of("--repo", project.toString(), "--java-home", home));
        if (sample.equals("B")) source.addAll(List.of("--profile", "prod"));
        if ("offline=true".equals(System.getProperty("fixtures.mode"))) source.add("--offline");
        var prefix = repeat ? "repeat-" : "";
        var inventory = evidence.resolve(prefix + "inventory.json");
        var plan = evidence.resolve(prefix + "plan.json");
        invoke("analyze", source, inventory, Inventory.class);
        var options = new ArrayList<>(target);
        options.addAll(INPUTS);
        options.addAll(List.of("--inventory", inventory.toString()));
        var decision = invoke("plan", options, plan, Plan.class);
        assertEquals(repeat ? "no_change" : "planned", decision.status());
        source.addAll(INPUTS);
        source.addAll(List.of("--plan", plan.toString(), "--output", output.toString()));
        if (sample.equals("C")) source.addAll(List.of("--target-java-home", jdk(17)));
        var report = invoke("apply", source, evidence.resolve(prefix + "validation.json"), Validation.class);
        assertEquals(report, JSON.readValue(Files.readAllBytes(output.resolve("validation.json")), Validation.class));
        assertEquals(decision.planDigest(), report.planDigest());
        assertEquals(decision.inputs().inventoryDigest(), report.inventoryDigest());
        assertEquals(PlanDigests.digest(report.stages().getLast().inventory()), report.finalInventoryDigest());
        assertTrue(report.checks().stream().anyMatch(c -> c.name().equals("securityScan") && c.status().equals("not_run")));
        return report;
    }

    private void onlyProperty(String sample, String key, String from, String to) throws Exception {
        String original = Files.readString(SAMPLES.resolve(sample + "/pom.xml"));
        assertEquals(original.replace("<" + key + ">" + from, "<" + key + ">" + to),
                Files.readString(temp.resolve("replay/pom.xml")));
    }

    private static String jdk(int major) {
        var variable = "JAVA" + major + "_HOME";
        String home = System.getenv(variable);
        assumeTrue(home != null && !home.isBlank(), "未验证，缺少 " + variable);
        return home;
    }

    private static <T> T invoke(String command, List<String> args, Path file, Class<T> type) throws Exception {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        var all = new ArrayList<>(List.of(command));
        all.addAll(args);
        int exit = Jvmender.run(all.toArray(String[]::new), new PrintStream(stdout, true, UTF_8),
                new PrintStream(stderr, true, UTF_8));
        String json = stdout.toString(UTF_8);
        assertEquals(1, json.lines().count());
        assertFalse(json.contains("FAKE_MARKER") || json.contains("jvmender-"));
        T result = JSON.readValue(json, type);
        Files.write(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(result));
        assertEquals(0, exit, stderr.toString(UTF_8));
        return result;
    }
}
