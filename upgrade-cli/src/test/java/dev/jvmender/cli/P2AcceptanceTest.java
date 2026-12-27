package dev.jvmender.cli;

import dev.jvmender.core.Inventory;
import dev.jvmender.core.Plan;
import dev.jvmender.core.Planning.Catalog;
import dev.jvmender.core.Planning.Policy;
import dev.jvmender.core.Planning.Target;
import dev.jvmender.core.Planning.VersionRange;
import dev.jvmender.git.Sources;
import dev.jvmender.planner.PlanDigests;
import dev.jvmender.planner.UpgradePlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.jvmender.cli.P1AcceptanceTest.git;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class P2AcceptanceTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Path FIXTURES = Path.of("src/test/resources/fixtures");
    private static final Path EVIDENCE = Path.of("target/p2");
    private static final String INPUTS = "src/test/resources/planning/";
    @TempDir Path temp;

    @Test
    void p21PlansOnlyTheVersionPropertyAndRecognizesTheUpdatedCommit() throws Exception {
        // Both commits are confined to a new disposable fixture repository.
        Path project = Files.createDirectory(temp.resolve("trusted A"));
        for (String file : List.of("pom.xml", "Dockerfile")) {
            String text = Files.readString(FIXTURES.resolve("A").resolve(file)).replace("\r\n", "\n");
            Files.writeString(project.resolve(file), text);
        }
        git(project, "init", "--quiet", "--template=", "-b", "main");
        git(project, "add", "--", "pom.xml", "Dockerfile");
        git(project, "commit", "-qm", "fixture A v1");
        Plan before = planCommit("2.1-before", project);
        assertEquals("planned", before.status());
        assertEquals(List.of("pom.xml"), before.files());
        assertEquals(1, before.steps().size());
        assertEquals(List.of(new Plan.Change("property", "pom.xml", "project/properties/annotations.version",
                8, "1.0.0", "1.0.1")), before.steps().getFirst().changes());

        Path pom = project.resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom).replace(">1.0.0<", ">1.0.1<"));
        git(project, "add", "--", "pom.xml");
        git(project, "commit", "-qm", "fixture A v2");
        Plan after = planCommit("2.1-after", project);
        assertNotEquals(before.inputs().source().commit(), after.inputs().source().commit());
        assertEquals("no_change", after.status());
        assertTrue(after.steps().isEmpty());
        assertTrue(after.files().isEmpty());
        assertTrue(after.blockers().isEmpty());
    }

    private Plan planCommit(String name, Path project) throws Exception {
        String sha = git(project, "rev-parse", "HEAD");
        String status = git(project, "status", "--porcelain", "--untracked-files=all");
        assertEquals("", status);
        String before = trackedDigest(project);
        Inventory inventory = analyze(name, project, "--ref", sha);
        assertEquals(sha, inventory.source().commit());
        assertEquals(before, inventory.source().contentSha256());
        Plan result = plan(name, name, 0, "--dependency", "org.jspecify:jspecify:1.0.1");
        assertEquals(inventory.source(), result.inputs().source());
        assertEquals("1.0.1", result.selected().version());
        String after = trackedDigest(project);
        String finalStatus = git(project, "status", "--porcelain", "--untracked-files=all");
        String diff = git(project, "diff", "--no-ext-diff", "HEAD", "--");
        assertEquals(sha, git(project, "rev-parse", "HEAD"));
        assertEquals(before, after);
        assertEquals("", finalStatus);
        assertEquals("", diff);
        save(name + "-workspace", Map.of("commit", sha, "before", before, "after", after,
                "statusBefore", status, "statusAfter", finalStatus, "gitDiff", diff));
        return result;
    }

    private String trackedDigest(Path project) throws Exception {
        Path copy = Files.createTempDirectory(temp, "snapshot-");
        for (String file : List.of("pom.xml", "Dockerfile")) {
            Files.copy(project.resolve(file), copy.resolve(file));
        }
        return Sources.digest(copy);
    }

    @Test
    void p22ResolvesExactAndLineTargetsReproduciblyWithOrderedMigrationSteps() throws Exception {
        Path project = FIXTURES.resolve("C");
        String before = Sources.digest(project);
        Inventory inventory = analyze("2.2", project);
        assertEquals(before, inventory.source().contentSha256());
        assertTrue(inventory.modules().getFirst().evidence().stream()
                .anyMatch(e -> e.kind().equals("sqlApi") && e.raw().equals("javax.sql.DataSource")));
        for (boolean exact : List.of(true, false)) {
            String name = exact ? "2.2-exact" : "2.2-line";
            String[] target = exact ? new String[]{"--jdk", "17", "--spring-boot", "3.5.3"}
                    : new String[]{"--spring-boot", "3.5.x"};
            Plan result = plan(name, "2.2", 0, target);
            Plan repeat = plan(name + "-repeat", "2.2", 0, target);
            assertEquals(result.planDigest(), repeat.planDigest());
            assertEquals(result.planId(), repeat.planId());
            assertEquals(result.steps(), repeat.steps());
            assertEquals("planned", result.status());
            assertEquals(inventory.source(), result.inputs().source());
            assertEquals(exact ? "3.5.3" : "3.5.x", result.requested().version());
            assertEquals(exact ? "3.5.3" : "3.5.10", result.selected().version());
            assertEquals(17, result.selected().jdk());
            assertMigration(result);
            assertEquals(before, Sources.digest(project));
        }
        save("2.2-workspace", Map.of("before", before, "after", Sources.digest(project)));
    }

    private static void assertMigration(Plan result) {
        assertEquals(Set.of("pom.xml", "Dockerfile", "src/main/java/fixture/LegacyApplication.java",
                "src/main/resources/application.properties"), Set.copyOf(result.files()));
        assertEquals(List.of("boot-2.7", "jdk-17", "boot-3"), result.steps().stream().map(Plan.Step::id).toList());
        List<String> previous = List.of();
        for (Plan.Step step : result.steps()) {
            assertEquals(previous, step.dependsOn());
            previous = List.of(step.id());
            assertTrue(step.modules().contains("."));
            assertFalse(step.verification().isEmpty());
            assertFalse(step.ruleIds().isEmpty());
            assertTrue(step.changes().stream().noneMatch(c -> c.kind().equals("sqlApi")
                    || c.before().contains("javax.sql") || c.after().contains("jakarta.sql")));
        }
        for (String kind : List.of("bootParent", "bootPlugin")) {
            assertEquals("2.7.18", change(result.steps().getFirst(), kind).after());
            assertEquals("2.7.18", change(result.steps().getLast(), kind).before());
            assertEquals(result.selected().version(), change(result.steps().getLast(), kind).after());
        }
        var toolchain = result.steps().get(1);
        assertEquals("17", change(toolchain, "javaTarget").after());
        assertEquals("17", change(toolchain, "testJdk").after());
        assertEquals("eclipse-temurin:17-jre", change(toolchain, "runtime").after());
        var boot = result.steps().getLast();
        assertEquals("jakarta.servlet.http.HttpServletRequest", change(boot, "servletApi").after());
        assertEquals("server.max-http-request-header-size", change(boot, "configKey").after());
    }

    private static Plan.Change change(Plan.Step step, String kind) {
        return step.changes().stream().filter(c -> c.kind().equals(kind)).findFirst().orElseThrow();
    }

    @Test
    void p23ReportsConflictsWithoutFallbackStepsOrSourceChanges() throws Exception {
        Path project = FIXTURES.resolve("C");
        String before = Sources.digest(project);
        assertEquals(before, analyze("2.3", project).source().contentSha256());
        var conflict = plan("2.3-conflict", "2.3", 3, "--jdk", "8", "--spring-boot", "3.5.3");
        assertEquals(8, conflict.requested().jdk());
        assertBlocked(conflict, "JDK_BOOT_CONFLICT", "3.5.3");
        assertEquals(before, Sources.digest(project));
        var missing = plan("2.3-missing", "2.3", 3, "--jdk", "17", "--spring-boot", "3.5.4");
        assertBlocked(missing, "CANDIDATE_MISSING", "3.5.4");
        assertEquals(before, Sources.digest(project));
        save("2.3-workspace", Map.of("before", before, "after", Sources.digest(project)));
    }

    @Test
    void explicitBootPinsCannotBeUpgradedThroughTheParentAlone() throws Exception {
        Path project = Files.createDirectory(temp.resolve("pinned"));
        Path source = FIXTURES.resolve("C");
        Files.copy(source.resolve("Dockerfile"), project.resolve("Dockerfile"));
        String starter = "<artifactId>spring-boot-starter-web</artifactId>";
        Files.writeString(project.resolve("pom.xml"), Files.readString(source.resolve("pom.xml"))
                .replace(starter, starter + "<version>2.5.15</version>"));
        String before = Sources.digest(project);
        var inventory = analyze("pinned", project);
        assertTrue(inventory.resolvedVersions().stream().anyMatch(c ->
                c.artifact().endsWith(":spring-boot-starter-web:jar") && c.managedBy().getFirst().kind().equals("direct")));
        var report = plan("pinned", "pinned", 3, "--spring-boot", "3.5.3");
        assertBlocked(report, "BOOT_CONTROL_UNCERTAIN", "3.5.3");
        assertEquals(before, Sources.digest(project));
    }

    @Test
    void snapshotOrderDoesNotMatterButMissingEvidenceAndPluginRestrictionsDo() throws Exception {
        var inventory = analyze("guards", FIXTURES.resolve("C"));
        var policy = JSON.readValue(Files.readString(Path.of(INPUTS, "policy.json")), Policy.class);
        var catalog = JSON.readValue(Files.readString(Path.of(INPUTS, "candidates.json")), Catalog.class);
        var planner = new UpgradePlanner();
        String boot = "org.springframework.boot:spring-boot-starter-parent";
        var line = new Target(boot, "3.5.x", null);
        Plan original = planner.plan(inventory, line, catalog, policy);
        var capped = withBootRange(policy, null, "3.5.9");
        assertEquals("3.5.9", planner.plan(inventory, line, catalog, capped).selected().version());
        assertBlocked(planner.plan(inventory, new Target(boot, "3.5.10", 17), catalog, capped),
                "VERSION_OUT_OF_RANGE", "3.5.10");
        assertBlocked(planner.plan(inventory, line, catalog, withBootRange(policy, "3.5.0", null)),
                "VERSION_OUT_OF_RANGE", "3.5.x");
        var reordered = new Catalog(1, catalog.version(), catalog.candidates().reversed());
        assertEquals(original.planDigest(), planner.plan(inventory, line, reordered, policy).planDigest());
        var missingPlugin = new Catalog(1, catalog.version(), catalog.candidates().stream()
                .filter(c -> !(c.artifact().endsWith(":spring-boot-maven-plugin") && c.version().equals("3.5.10")))
                .toList());
        var alternative = planner.plan(inventory, line, missingPlugin, policy);
        assertEquals("3.5.9", alternative.selected().version());
        assertNotEquals(original.inputs().catalogDigest(), alternative.inputs().catalogDigest());
        assertBlocked(planner.plan(inventory, new Target(boot, "3.5.10", 17), missingPlugin, policy),
                "CANDIDATE_MISSING", "3.5.10");
        var missingBridge = new Catalog(1, catalog.version(), catalog.candidates().stream()
                .filter(c -> !c.version().equals("2.7.18")).toList());
        assertBlocked(planner.plan(inventory, line, missingBridge, policy), "CANDIDATE_MISSING", "3.5.x");
        var data = inventory.modules().getFirst();
        var evidence = new ArrayList<>(data.evidence());
        evidence.add(new Inventory.Declaration("javaParseError", "src/main/java/Invalid.java",
                data.coordinates(), "compilationUnit", 1, "unparsed"));
        var module = new Inventory.Module(data.path(), data.coordinates(), data.activeProfiles(), data.compileTarget(),
                data.testJdk(), data.testEvidence(), data.runtime(), data.runtimeEvidence(), evidence);
        var broken = new Inventory(1, "analyzed", true, inventory.source(), inventory.build(), List.of(module),
                inventory.resolvedVersions(), inventory.checks(), null, null);
        assertBlocked(planner.plan(broken, line, catalog, policy), "JAVA_EVIDENCE_INCOMPLETE", "3.5.x");
    }

    private static Policy withBootRange(Policy policy, String minimum, String maximum) {
        var ranges = new ArrayList<>(policy.versionRanges());
        ranges.add(new VersionRange("org.springframework.boot:spring-boot", minimum, maximum));
        return new Policy(1, policy.version(), policy.allowedRepositories(), policy.allowPrerelease(),
                policy.allowMajor(), ranges, policy.allowedPaths(), policy.requiredModules(), policy.requireSmokeTest());
    }

    private static void assertBlocked(Plan plan, String code, String requested) {
        assertEquals("review", plan.status());
        assertEquals(requested, plan.requested().version());
        if (plan.selected() != null) assertEquals(requested, plan.selected().version());
        assertTrue(plan.steps().isEmpty());
        assertTrue(plan.files().isEmpty());
        var blocker = plan.blockers().stream().filter(b -> b.code().equals(code)).findFirst().orElseThrow();
        assertFalse(blocker.reason().isBlank());
        assertFalse(blocker.alternatives().isEmpty());
        assertTrue(plan.rules().stream().anyMatch(rule -> rule.id().equals(blocker.ruleId())));
    }

    private static Inventory analyze(String name, Path project, String... options) throws Exception {
        var args = new ArrayList<>(List.of("analyze", "--repo", project.toString()));
        if ("offline=true".equals(System.getProperty("fixtures.mode"))) args.add("--offline");
        args.addAll(List.of(options));
        Inventory result = invoke(name + "-inventory", args, 0, Inventory.class);
        assertEquals("analyzed", result.status());
        assertTrue(result.complete());
        return result;
    }

    private static Plan plan(String name, String fixture, int exit, String... options) throws Exception {
        Path input = EVIDENCE.resolve(fixture + "-inventory.json");
        String before = Files.readString(input);
        var args = new ArrayList<>(List.of("plan", "--inventory", input.toString(),
                "--candidates", INPUTS + "candidates.json", "--policy", INPUTS + "policy.json"));
        args.addAll(List.of(options));
        Plan result = invoke(name, args, exit, Plan.class);
        assertEquals(before, Files.readString(input));
        assertEquals(1, result.schemaVersion());
        assertNull(result.patchRef());
        assertTrue(result.planDigest().matches("[0-9a-f]{64}"));
        assertEquals(result.planDigest(), PlanDigests.planDigest(result));
        assertEquals("plan-" + result.planDigest().substring(0, 24), result.planId());
        assertFalse(result.rules().isEmpty());
        for (var rule : result.rules()) {
            assertFalse(rule.source().isBlank());
            assertFalse(rule.scope().isBlank());
            assertFalse(rule.version().isBlank());
        }
        return result;
    }

    private static <T> T invoke(String name, List<String> args, int expected, Class<T> type) throws Exception {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int exit = Jvmender.run(args.toArray(String[]::new), new PrintStream(stdout, true, UTF_8),
                new PrintStream(stderr, true, UTF_8));
        String json = stdout.toString(UTF_8);
        String summary = stderr.toString(UTF_8);
        assertEquals(expected, exit, summary);
        assertEquals(1, json.lines().count());
        assertFalse(summary.isBlank());
        T result = JSON.readValue(json, type);
        save(name, result);
        Files.writeString(EVIDENCE.resolve(name + ".txt"), "exit=" + exit + "\n" + summary);
        return result;
    }

    private static void save(String name, Object result) throws Exception {
        Files.createDirectories(EVIDENCE);
        Files.writeString(EVIDENCE.resolve(name + ".json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }
}
