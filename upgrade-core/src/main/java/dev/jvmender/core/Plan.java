package dev.jvmender.core;

import dev.jvmender.core.Planning.Target;

import java.util.List;

/** Reviewable instructions, never a patch or a record of completed verification. */
public record Plan(int schemaVersion, String status, String planId, String planDigest, Inputs inputs,
                   Target requested, Target selected, List<Inventory.Module> modules, List<Resolution> resolvedVersions,
                   List<Rule> rules, List<String> preconditions, List<Step> steps, List<String> files, List<Blocker> blockers,
                   List<Check> checks, String patchRef, Inventory.Problem error) {

    public record Inputs(Inventory.SourceSnapshot source, Inventory.BuildContext build,
                         String inventoryDigest, String environmentDigest, String catalogVersion, String catalogDigest,
                         String policyVersion, String policyDigest, String rulesVersion, String rulesDigest) {}

    public record Rule(String id, String version, String scope, String basis, String source, String checkedOn) {}

    public record Resolution(String module, String artifact, String current, String target, String repository, String reason) {}

    public record Step(String id, List<String> dependsOn, List<String> modules, List<String> ruleIds,
                       List<Change> changes, List<String> verification) {}

    public record Change(String kind, String file, String locator, int line, String before, String after) {}

    public record Blocker(String code, String ruleId, String module, String reason, List<String> alternatives) {}

    public record Check(String name, String status) {}

    public Plan withDigest(String digest) {
        return new Plan(schemaVersion, status, "plan-" + digest.substring(0, 24), digest, inputs,
                requested, selected, modules, resolvedVersions, rules, preconditions, steps, files, blockers, checks, patchRef, error);
    }
}
