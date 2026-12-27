package dev.jvmender.engine;

import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Execution.Build;
import dev.jvmender.core.Inventory;
import dev.jvmender.core.Inventory.Component;
import dev.jvmender.core.Inventory.Declaration;
import dev.jvmender.core.Planning.*;
import dev.jvmender.planner.UpgradePlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VerificationTest {
    private static final String BOM = "example:platform";
    private static final String CODEC = "example:codec";
    private static final Policy POLICY = new Policy(1, "policy", List.of("central"), false, false,
            List.of(new VersionRange(CODEC, null, "2.0.1")), List.of("api/pom.xml"), List.of("api"), false);
    private static final Catalog CATALOG = new Catalog(1, "snapshot",
            List.of(new Candidate(BOM, "1.1.0", "central", true)));
    private static final List<String> JDK = List.of("17.0.10");
    private static final List<String> TESTS = List.of("api#" + "a".repeat(64), "api#" + "b".repeat(64));

    @Test
    void bomUpgradeCannotChangeAddOrRemoveUnrelatedDependencies() {
        var before = inventory("1.0.0", component("example:other", "1.0.0", "2.0.0"));
        var after = inventory("1.1.0", component("example:other", "1.0.0", "2.0.1"));
        rejected("DEPENDENCY_DRIFT", () -> verify(before, after));
        rejected("DEPENDENCY_DRIFT", () -> verify(inventory("1.0.0"), after));
        rejected("DEPENDENCY_DRIFT", () -> verify(before, inventory("1.1.0")));
    }

    @Test
    void managedComponentsMustRespectPolicyAndTheBomMustActuallyChange() throws Failure {
        var before = inventory("1.0.0", component(BOM, "1.0.0", "2.0.0"));
        verify(before, inventory("1.1.0", component(BOM, "1.1.0", "2.0.1")));
        rejected("TARGET_MISMATCH", () -> verify(before, before));
        for (String version : List.of("2.0.2", "2.0.1-RC1", "1.9.9")) {
            var after = inventory("1.1.0", component(BOM, "1.1.0", version));
            rejected("DEPENDENCY_DRIFT", () -> verify(before, after));
        }
    }

    @Test
    void equalCountsCannotMaskReplacedOrSkippedTests() throws Failure {
        var observed = inventory("1.1.0");
        var baseline = build(TESTS, 0, JDK, "passed");
        Verification.tests(observed, baseline, baseline, POLICY, false, false);
        var replacement = build(List.of(TESTS.getFirst(), TESTS.getFirst()), 0, JDK, "passed");
        var skipped = build(TESTS, 1, JDK, "passed");
        rejected("TEST_REDUCED", () -> Verification.tests(observed, replacement, baseline, POLICY, false, false));
        rejected("TEST_REDUCED", () -> Verification.tests(observed, baseline, replacement, POLICY, false, false));
        rejected("TEST_SKIPPED", () -> Verification.tests(observed, skipped, baseline, POLICY, false, false));
        var otherModule = build(List.of("api-client#" + "a".repeat(64)), 0, JDK, "passed");
        rejected("MODULE_UNTESTED", () -> Verification.tests(observed, otherModule, null, POLICY, false, false));
        var nested = build(List.of("api/example#" + "a".repeat(64)), 0, JDK, "passed");
        rejected("TEST_REPORT_INVALID", () -> Verification.tests(observed, nested, null, POLICY, false, false));
    }

    @Test
    void bootRequiresTheProbeAndEveryObservedTestJvmToMatch() throws Failure {
        var observed = inventory("1.1.0");
        var baseline = build(TESTS, 0, List.of("1.8.0_221"), "passed");
        Verification.tests(observed, build(TESTS, 0, JDK, "passed"), baseline, POLICY, true, true);
        for (String probe : List.of("missing", "failed", "not_requested")) {
            var result = build(TESTS, 0, JDK, probe);
            rejected("SMOKE_MISSING", () -> Verification.tests(observed, result, baseline, POLICY, true, true));
        }
        for (var jdks : List.of(List.<String>of(), List.of("unknown"), List.of("17.0.10", "1.8.0_221"))) {
            var result = build(TESTS, 0, jdks, "passed");
            rejected("TEST_JDK_MISMATCH", () -> Verification.tests(observed, result, baseline, POLICY, true, true));
        }
    }

    @Test
    void scopeRequiresEveryPlannedChangeAndNoOtherFiles(@TempDir Path temp) throws Exception {
        var before = Files.createDirectory(temp.resolve("before"));
        var after = Files.createDirectory(temp.resolve("after"));
        var expected = List.of("pom.xml");
        for (var root : List.of(before, after)) {
            Files.writeString(root.resolve("pom.xml"), "before");
            Files.writeString(root.resolve("README.md"), "docs");
        }
        rejected("PATCH_SCOPE", () -> Verification.scope(before, after, expected));
        Files.writeString(after.resolve("pom.xml"), "after");
        Verification.scope(before, after, expected);
        rejected("PATCH_SCOPE", () -> Verification.scope(before, after, List.of("pom.xml", "README.md")));
        Files.writeString(after.resolve("README.md"), "unexpected");
        rejected("PATCH_SCOPE", () -> Verification.scope(before, after, expected));
        Files.writeString(after.resolve("README.md"), "docs");
        Files.writeString(after.resolve("new.txt"), "unexpected");
        rejected("PATCH_SCOPE", () -> Verification.scope(before, after, expected));
        rejected("PATCH_SCOPE", () -> Verification.scope(after, before, expected));
    }

    private static void rejected(String code, Executable action) {
        assertEquals(code, assertThrows(Failure.class, action).code);
    }

    private static void verify(Inventory before, Inventory after) throws Failure {
        var plan = new UpgradePlanner().plan(before, new Target(BOM, "1.1.0", null), CATALOG, POLICY);
        assertEquals("planned", plan.status());
        Verification.dependencies(plan, plan.steps().getFirst(), POLICY, before, after, Verification.changes(before, after));
    }

    private static Component component(String bom, String version, String codec) {
        String artifact = CODEC + ":jar";
        return new Component("api", artifact, codec, "compile", true, List.of(List.of(artifact + ":" + codec)),
                List.of(new Declaration("import", "api/pom.xml", bom + ":" + version, locator(bom), 12, version)),
                List.of());
    }

    private static String locator(String bom) {
        return "project/dependencyManagement/dependencies/dependency[" + bom + "]/version";
    }

    private static Inventory inventory(String version, Component... components) {
        var bom = new Declaration("bomVersion", "api/pom.xml", BOM, locator(BOM), 12, version);
        var module = new Inventory.Module("api", "example:api:1", List.of(), "17", "17",
                "surefire.jdkToolchain.version", "unknown", "unknown", List.of(bom));
        var client = new Inventory.Module("api-client", "example:api-client:1", List.of(), "17", "17",
                "surefire.jdkToolchain.version", "unknown", "unknown");
        return new Inventory(1, "analyzed", true,
                new Inventory.SourceSnapshot("local", null, null, "a".repeat(64), ".", List.of()),
                new Inventory.BuildContext("3.9.16", JDK.getFirst(), "test", true), List.of(module, client),
                List.of(components), List.of(new Inventory.Check("source", "passed", 0),
                new Inventory.Check("analyze", "passed", 0)), null, null);
    }

    private static Build build(List<String> passed, int skipped, List<String> jdks, String probe) {
        return new Build("mvn verify", 0, null, ".", passed.size(), skipped, 0, 0, passed, jdks, probe,
                "passed".equals(probe) ? "GET /probe 200 GET no-db" : null, 0);
    }
}
