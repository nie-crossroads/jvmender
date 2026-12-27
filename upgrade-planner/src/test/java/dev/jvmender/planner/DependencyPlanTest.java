package dev.jvmender.planner;

import dev.jvmender.core.Inventory;
import dev.jvmender.core.Inventory.Component;
import dev.jvmender.core.Inventory.Declaration;
import dev.jvmender.core.Plan;
import dev.jvmender.core.Planning.Candidate;
import dev.jvmender.core.Planning.Catalog;
import dev.jvmender.core.Planning.Policy;
import dev.jvmender.core.Planning.Target;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DependencyPlanTest {
    private static final String CODEC = "org.example:codec";
    private static final String WEB = "org.springframework.boot:spring-boot-starter-web";
    private static final String ROOT = "fixture:parent:1";
    private static final String MANAGEMENT = "project/dependencyManagement/dependencies/dependency[";
    private static final Declaration PROPERTY = new Declaration("property", "pom.xml", ROOT,
            "project/properties/codec.version", 8, "1.0.0");
    private static final Target UPGRADE = new Target(CODEC, "1.0.1", null);
    private static final Catalog CATALOG = new Catalog(1, "snapshot", List.of(
            new Candidate(CODEC, "1.0.1", "central", true),
            new Candidate(WEB, "3.5.3", "central", true)));
    private static final Policy POLICY = policy(List.of("pom.xml", "api/pom.xml", "worker/pom.xml"), List.of(), false);
    private final UpgradePlanner planner = new UpgradePlanner();

    @Test
    void inheritedBomIsChangedOnceAtTheRootProperty() {
        String bom = "org.example:foundation-bom";
        var reference = new Declaration("bomVersion", "pom.xml", bom,
                "project/properties/foundation.version", 8, "1.0.0");
        var component = new Component("api", CODEC + ":jar", "2.3.4", "compile", true,
                List.of(List.of(CODEC + ":jar:2.3.4")), List.of(
                new Declaration("bom", null, bom + ":1.0.0", "dependencyManagement/dependencies/dependency[" + CODEC
                        + "]/version", 12, null),
                new Declaration("import", "pom.xml", bom + ":1.0.0", MANAGEMENT + bom + "]/version",
                        19, "${foundation.version}"),
                new Declaration("property", "pom.xml", ROOT, reference.locator(), 8, "1.0.0")), List.of());
        var inventory = withReferences(inventory(component), reference);
        var plan = modelPlan(inventory, bom, "1.0.1", POLICY);
        assertEquals("planned", plan.status());
        assertEquals(4, plan.resolvedVersions().size());
        var step = plan.steps().getFirst();
        assertEquals("pom-reference", step.id());
        assertEquals(List.of(".", "api", "smoke", "worker"), step.modules());
        assertEquals(List.of(new Plan.Change("property", "pom.xml", reference.locator(), 8, "1.0.0", "1.0.1")),
                step.changes());
        assertEquals("no_change", modelPlan(inventory, bom, "1.0.0", POLICY).status());
        review(modelPlan(inventory, bom, "1.0.1", policy(List.of("api/pom.xml"), List.of(), false)));
        review(planner.plan(inventory, UPGRADE, CATALOG, POLICY));
    }

    @Test
    void directReferencesUseTheirOwnCoordinatesAndRejectMixedRolesAndPropertyReuse() {
        var bom = new Declaration("bomVersion", "pom.xml", "g:bom",
                MANAGEMENT + "g:bom]/version", 15, "1.0.0");
        var parent = new Declaration("parentVersion", "pom.xml", "g:parent", "project/parent/version", 4, "1.0.0");
        var both = withReferences(inventory(), bom, parent);
        for (var ref : List.of(bom, parent)) {
            var plan = modelPlan(both, ref.model(), "1.0.1", POLICY);
            assertEquals("planned", plan.status());
            assertEquals(List.of(new Plan.Change(ref == bom ? "import" : "parentReference", "pom.xml",
                    ref.locator(), ref.line(), "1.0.0", "1.0.1")), plan.steps().getFirst().changes());
        }
        var mixed = new Declaration("parentVersion", "pom.xml", "g:bom", "project/parent/version", 4, "1.0.0");
        review(modelPlan(withReferences(inventory(), bom, mixed), "g:bom", "1.0.1", POLICY));
        var shared = new Declaration("bomVersion", "pom.xml", "g:bom", PROPERTY.locator(), 8, "1.0.0");
        var reused = withReferences(inventory(inherited("api")), shared);
        review(modelPlan(reused, "g:bom", "1.0.1", POLICY));
        review(planner.plan(reused, UPGRADE, CATALOG, POLICY));
    }

    private Plan modelPlan(Inventory source, String ga, String version, Policy policy) {
        var catalog = new Catalog(1, "snapshot", List.of(new Candidate(ga, version, "central", true)));
        return planner.plan(source, new Target(ga, version, null), catalog, policy);
    }

    private static Inventory withReferences(Inventory source, Declaration... references) {
        var modules = source.modules().stream().map(m -> new Inventory.Module(m.path(), m.coordinates(),
                m.activeProfiles(), m.compileTarget(), m.testJdk(), m.testEvidence(), m.runtime(), m.runtimeEvidence(),
                List.of(references))).toList();
        return new Inventory(1, "analyzed", true, source.source(), source.build(), modules, source.resolvedVersions(),
                source.checks(), null, null);
    }

    @Test
    void directBootDependencyCannotBypassJdkCompatibility() {
        var source = inventory(direct("api", WEB, "2.5.15"));
        review(planner.plan(source, new Target(WEB, "3.5.3", null), CATALOG, POLICY));
    }

    @Test
    void sharedPropertyAffectingAnotherManagedTransitiveDependencyRequiresReview() {
        var other = new Component("api", "org.example:helper:jar", "1.0.0", "compile", false,
                List.of(List.of(CODEC + ":jar:1.0.0", "org.example:helper:jar:1.0.0")),
                List.of(new Declaration("parent", "pom.xml", ROOT,
                        MANAGEMENT + "org.example:helper]/version", 22, "${codec.version}"), PROPERTY), List.of());
        review(planner.plan(inventory(inherited("api"), other), UPGRADE, CATALOG, POLICY));
    }

    @Test
    void contradictorySelectionsInOneModuleAreNotTwoEditableVersions() {
        var first = inherited("api");
        var second = direct("api", CODEC, "0.9.0");
        review(planner.plan(inventory(first, second), UPGRADE, CATALOG, POLICY));
        review(planner.plan(inventory(second, first), UPGRADE, CATALOG, POLICY));
    }

    @Test
    void oneSharedPropertyChangeCoversAllConsumersAndRequiredTests() {
        var constraints = policy(List.of("pom.xml"), List.of("smoke"), true);
        var api = inherited("api");
        var worker = inherited("worker");
        var plan = planner.plan(inventory(api, worker), UPGRADE, CATALOG, constraints);
        assertEquals("planned", plan.status());
        assertEquals(List.of("pom.xml"), plan.files());
        assertEquals(1, plan.steps().size());
        var step = plan.steps().getFirst();
        assertEquals(List.of("api", "smoke", "worker"), step.modules());
        assertEquals(List.of(new Plan.Change("property", "pom.xml", PROPERTY.locator(), 8, "1.0.0", "1.0.1")),
                step.changes());
        assertTrue(step.verification().stream().anyMatch(check -> check.contains("冒烟")));
        assertEquals(plan.planDigest(), planner.plan(inventory(worker, api), UPGRADE, CATALOG, constraints).planDigest());
    }

    @Test
    void forbiddenSecondPathDiscardsTheEntirePlan() {
        var source = inventory(direct("api", CODEC, "1.0.0"), direct("worker", CODEC, "1.0.0"));
        var unrestricted = planner.plan(source, UPGRADE, CATALOG, POLICY);
        assertEquals(List.of("api/pom.xml", "worker/pom.xml"), unrestricted.files());
        review(planner.plan(source, UPGRADE, CATALOG, policy(List.of("api/pom.xml"), List.of(), false)));
    }

    @Test
    void missingRequiredModuleOrIncompleteInventoryBlocksPlanning() {
        var source = inventory(inherited("api"));
        review(planner.plan(source, UPGRADE, CATALOG, policy(List.of("pom.xml"), List.of("missing"), false)));
        var incomplete = new Inventory(1, "analyzed", false, source.source(), source.build(), source.modules(),
                source.resolvedVersions(), source.checks(), null, null);
        review(planner.plan(incomplete, UPGRADE, CATALOG, POLICY));
    }

    @Test
    void matchingVersionNumbersDoNotMakeAnImportedBomAComponentControlPoint() {
        var model = "org.example:foundation-bom:1.0.0";
        var component = new Component("api", CODEC + ":jar", "1.0.0", "compile", true,
                List.of(List.of(CODEC + ":jar:1.0.0")), List.of(
                new Declaration("bom", null, model, "dependencyManagement/dependencies/dependency[" + CODEC + "]/version",
                        12, null),
                new Declaration("import", "pom.xml", model, MANAGEMENT + "org.example:foundation-bom]/version",
                        19, "1.0.0")), List.of());
        review(planner.plan(inventory(component), UPGRADE, CATALOG, POLICY));
    }

    private static void review(Plan plan) {
        assertEquals("review", plan.status());
        assertFalse(plan.blockers().isEmpty());
        assertTrue(plan.files().isEmpty());
        assertTrue(plan.steps().isEmpty());
        assertNull(plan.patchRef());
    }

    private static Component inherited(String module) {
        return new Component(module, CODEC + ":jar", "1.0.0", "compile", true,
                List.of(List.of(CODEC + ":jar:1.0.0")), List.of(
                new Declaration("parent", "pom.xml", ROOT, MANAGEMENT + CODEC + "]/version", 15, "${codec.version}"),
                PROPERTY), List.of());
    }

    private static Component direct(String module, String artifact, String version) {
        var declaration = new Declaration("direct", module + "/pom.xml", "fixture:" + module + ":1",
                "project/dependencies/dependency[" + artifact + "]/version", 12, version);
        return new Component(module, artifact + ":jar", version, "compile", true,
                List.of(List.of(artifact + ":jar:" + version)), List.of(declaration), List.of());
    }

    private static Inventory inventory(Component... components) {
        var modules = List.of(".", "api", "worker", "smoke").stream().map(path ->
                new Inventory.Module(path, path.equals(".") ? ROOT : "fixture:" + path + ":1", List.of(),
                        "8", "8", "surefire.jdkToolchain.version", "unknown", "unknown")).toList();
        return new Inventory(1, "analyzed", true,
                new Inventory.SourceSnapshot("local", null, null, "a".repeat(64), ".", List.of()),
                new Inventory.BuildContext("3.9.16", "1.8.0_442", "Eclipse Adoptium", true), modules,
                List.of(components), List.of(new Inventory.Check("source", "passed", 1),
                new Inventory.Check("analyze", "passed", 2)), null, null);
    }

    private static Policy policy(List<String> files, List<String> required, boolean smoke) {
        return new Policy(1, "policy", List.of("central"), false, true, List.of(), files, required, smoke);
    }
}
