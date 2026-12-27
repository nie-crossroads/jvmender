package dev.jvmender.core;

import java.util.List;

/** A step diff is diagnostic evidence. Only patchRef references a deliverable. */
public record Validation(int schemaVersion, String status, String planId, String planDigest,
                         Inventory.SourceSnapshot source, String inventoryDigest, String finalInventoryDigest,
                         List<Inventory.Component> resolvedVersions, List<Inventory.Check> checks,
                         List<Stage> stages, List<Mismatch> mismatches, String patchRef, String patchDigest,
                         Inventory.Problem error) {

    public record Stage(String id, String status, String diffRef, String diffDigest, Inventory inventory,
                        Execution.Build build, List<Delta> changes) {}

    public record Delta(String module, String artifact, String before, String after) {}

    public record Mismatch(String field, String expectedDigest, String actualDigest) {}
}
