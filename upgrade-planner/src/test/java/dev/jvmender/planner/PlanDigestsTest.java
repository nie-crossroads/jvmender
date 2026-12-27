package dev.jvmender.planner;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static dev.jvmender.planner.PlanDigests.digest;
import static org.junit.jupiter.api.Assertions.*;

class PlanDigestsTest {
    @Test
    void canonicalUtf8ObjectHasKnownSha256AcrossPlatforms() {
        // Exact bytes of {"a":"中文","b":1}, without BOM or newline.
        assertEquals("78d145429acf033939ca3676748013583b73c65617891b3f6f0cd3cb64fc2dfd",
                digest(Map.of("b", 1, "a", "中文")));
    }

    @Test
    void ignoresBookkeepingAndUnorderedSetsButKeepsStepAndEdgeOrder() {
        var paths = List.of(List.of("a", "b", "c"), List.of("d", "c"));
        var original = Map.of("paths", paths, "checks", List.of(Map.of("durationMs", 12, "name", "source")));
        assertEquals(digest(original), digest(Map.of("checks", List.of(Map.of("name", "source", "durationMs", 75)),
                "paths", paths.reversed(), "planDigest", "old", "planId", "runtime")));
        assertNotEquals(digest(original), digest(Map.of("checks", original.get("checks"),
                "paths", List.of(paths.getFirst().reversed(), paths.getLast()))));
        assertNotEquals(digest(Map.of("steps", List.of("jdk", "boot"))),
                digest(Map.of("steps", List.of("boot", "jdk"))));
    }
}
