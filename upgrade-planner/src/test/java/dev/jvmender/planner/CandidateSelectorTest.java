package dev.jvmender.planner;

import dev.jvmender.core.Planning.Candidate;
import dev.jvmender.core.Planning.Catalog;
import dev.jvmender.core.Planning.Policy;
import dev.jvmender.core.Planning.VersionRange;
import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.jvmender.planner.CandidateSelector.select;
import static dev.jvmender.planner.UpgradePlanner.allowedResolved;
import static org.junit.jupiter.api.Assertions.*;

class CandidateSelectorTest {
    private static final String ARTIFACT = "org.springframework.boot:spring-boot-starter-parent";
    private static final Policy STABLE = policy(false, true);

    @Test
    void rechecksActualTransitiveChangesAndAdditionsAgainstVersionPolicy() {
        var constraints = policy(false, false, new VersionRange(ARTIFACT, "3.5.3", null),
                new VersionRange(ARTIFACT, null, "3.5.10"));
        assertTrue(allowedResolved(ARTIFACT, null, "3.5.3", constraints));
        assertTrue(allowedResolved(ARTIFACT, "3.5.9", "3.5.10", constraints));
        assertFalse(allowedResolved(ARTIFACT, null, "3.5.2", constraints));
        assertFalse(allowedResolved(ARTIFACT, "3.5.9", "3.5.11", constraints));
        assertFalse(allowedResolved(ARTIFACT, "3.5.10", "3.5.9", constraints));
        assertFalse(allowedResolved(ARTIFACT, "2.7.18", "3.5.3", constraints));
        assertFalse(allowedResolved(ARTIFACT, null, "3.5.4-RC1", constraints));
        assertTrue(allowedResolved(ARTIFACT, "2.7.18", "3.5.4-RC1", policy(true, true)));
        assertFalse(allowedResolved(ARTIFACT, null, "3.5.x", STABLE));
        assertFalse(allowedResolved(ARTIFACT, "unknown", "3.5.3", STABLE));
        assertFalse(allowedResolved(ARTIFACT, "3.5.10", null, STABLE));
        assertFalse(allowedResolved(ARTIFACT + ":jar", null, "3.5.2", constraints));
    }

    @Test
    void exactIdentityIsStricterThanMavenPrecedence() {
        var catalog = catalog(version("3.5.3.RELEASE"), version("3.5.4"));
        blocked("CANDIDATE_MISSING", select(ARTIFACT, "2.5.15", "3.5.3", catalog, STABLE));
        var exact = select(ARTIFACT, "2.5.15", "3.5.3.RELEASE", catalog, STABLE);
        assertEquals("3.5.3.RELEASE", exact.version());
        assertEquals("central", exact.repository());
        assertNull(exact.code());
    }

    @Test
    void keepingAnExactCurrentVersionNeedsNoCatalogEntryButStillHonorsPolicy() {
        var kept = select(ARTIFACT, "3.5.3", "3.5.3", catalog(), STABLE);
        assertEquals("3.5.3", kept.version());
        assertNull(kept.repository());
        assertNull(kept.code());
        var minimum = policy(false, true, new VersionRange(ARTIFACT, "3.5.4", null));
        blocked("VERSION_OUT_OF_RANGE", select(ARTIFACT, "3.5.3", "3.5.3", catalog(), minimum));
    }

    @Test
    void lineSelectsHighestPermittedPatchInMavenOrderWithDeterministicTies() {
        var catalog = catalog(version("3.5.9"), version("3.5.10"), version("3.5.11-RC1"),
                new Candidate(ARTIFACT, "3.5.12", "private", true),
                new Candidate(ARTIFACT, "3.5.13", "central", false),
                new Candidate("other:artifact", "3.5.99", "central", true),
                version("3.50.0"), new Candidate(ARTIFACT, "3.5.10", "backup", true));
        var target = select(ARTIFACT, "2.5.15", "3.5.x", catalog, STABLE);
        assertEquals("3.5.10", target.version());
        assertEquals("backup", target.repository());
        assertEquals(target, select(ARTIFACT, "2.5.15", "3.5.x",
                new Catalog(1, "snapshot", catalog.candidates().reversed()), STABLE));
        assertEquals("3.50.0", select(ARTIFACT, "2.5.15", "3.x", catalog, STABLE).version());
        assertEquals("3.5.11-RC1", select(ARTIFACT, "2.5.15", "3.5.x", catalog, policy(true, true)).version());
    }

    @Test
    void intersectsInclusiveBoundsPerArtifactAndNeverDowngrades() {
        var policy = policy(false, false, new VersionRange(ARTIFACT, "3.5.10", null),
                new VersionRange(ARTIFACT, null, "3.5.10"), new VersionRange("other:artifact", null, "2.0"));
        var catalog = catalog(version("3.5.9"), version("3.5.10"), version("3.5.11"));
        assertEquals("3.5.10", select(ARTIFACT, "3.5.7", "3.5.x", catalog, policy).version());
        blocked("VERSION_OUT_OF_RANGE", select(ARTIFACT, "3.5.7", "3.5.9", catalog, policy));
        blocked("VERSION_OUT_OF_RANGE", select(ARTIFACT, "3.5.7", "3.5.11", catalog, policy));
        blocked("DOWNGRADE_DENIED", select(ARTIFACT, "3.5.12", "3.5.x", catalog, STABLE));
        blocked("MAJOR_DENIED", select(ARTIFACT, "2.5.15", "3.5.10", catalog, policy));
    }

    @Test
    void rejectsDisallowedOrUnresolvableTargetsWithoutFallingBack() {
        var catalog = catalog(version("3.5.4"), new Candidate(ARTIFACT, "3.5.3", "private", true),
                new Candidate(ARTIFACT, "3.5.2", "central", false));
        blocked("REPOSITORY_DENIED", select(ARTIFACT, "2.5.15", "3.5.3", catalog, STABLE));
        blocked("CANDIDATE_UNRESOLVABLE", select(ARTIFACT, "2.5.15", "3.5.2", catalog, STABLE));
        for (var suffix : List.of("-SNAPSHOT", "-RC1", ".M1", "-beta.2", "-alpha1", "-20260101.010000-1")) {
            String target = "3.5.3" + suffix;
            blocked("PRERELEASE_DENIED", select(ARTIFACT, "2.5.15", target, catalog(version(target)), STABLE));
        }
    }

    @Test
    void invalidVersionsProduceActionableDiagnosticsWithoutEchoingRawInput() {
        for (String target : List.of("unexpected", "3.5.x.1", "[3,4)", "3.5.+", "1".repeat(129))) {
            var result = select(ARTIFACT, "2.5.15", target, catalog(), STABLE);
            blocked("INVALID_VERSION", result);
            assertFalse(result.reason().contains(target));
        }
        blocked("INVALID_VERSION", select(ARTIFACT, "unknown", "3.5.x", catalog(), STABLE));
        blocked("INVALID_VERSION", select(ARTIFACT, "2.5.15", "3.5.x", catalog(version("3.5.x")), STABLE));
    }

    private static void blocked(String code, CandidateSelector.Selection selection) {
        assertEquals(code, selection.code());
        assertNull(selection.version());
        assertNull(selection.repository());
        assertFalse(selection.reason().isBlank());
        assertFalse(selection.alternatives().isEmpty());
    }

    private static Catalog catalog(Candidate... entries) {
        return new Catalog(1, "snapshot", List.of(entries));
    }

    private static Candidate version(String version) {
        return new Candidate(ARTIFACT, version, "central", true);
    }

    private static Policy policy(boolean prerelease, boolean major, VersionRange... ranges) {
        return new Policy(1, "policy", List.of("central", "backup"), prerelease, major,
                List.of(ranges), List.of("pom.xml"), List.of("."), false);
    }
}
