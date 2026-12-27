package dev.jvmender.core;

import java.util.List;

/** Version 1, shared between local and hosted callers. Only complete inventories carry modules. */
public record Inventory(
        int schemaVersion, String status, boolean complete, SourceSnapshot source, BuildContext build,
        List<Module> modules, List<Component> resolvedVersions, List<Check> checks, String patchRef, Problem error) {

    public record SourceSnapshot(String repository, String ref, String commit, String contentSha256,
                                 String buildRoot, List<String> profiles) {}

    public record BuildContext(String mavenVersion, String mavenJdk, String jdkVendor, boolean offline) {}

    public record Module(String path, String coordinates, List<String> activeProfiles, String compileTarget,
                         String testJdk, String testEvidence, String runtime, String runtimeEvidence,
                         List<Declaration> evidence) {
        public Module {
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }

        public Module(String path, String coordinates, List<String> activeProfiles, String compileTarget,
                      String testJdk, String testEvidence, String runtime, String runtimeEvidence) {
            this(path, coordinates, activeProfiles, compileTarget, testJdk, testEvidence, runtime, runtimeEvidence, List.of());
        }
    }

    public record Component(String module, String artifact, String version, String scope, boolean direct,
                            List<List<String>> paths, List<Declaration> managedBy, List<Omission> omitted) {}

    /** file is repository-relative. External models are identified by coordinates, never cache paths. */
    public record Declaration(String kind, String file, String model, String locator, int line, String raw) {}

    public record Omission(List<String> path, String requestedVersion, String reason) {}

    public record Check(String name, String status, long durationMs) {}

    public record Problem(String code, String stage, boolean retryable, String module, String message) {}

    public static Inventory failed(SourceSnapshot source, List<Check> checks, Problem error) {
        return new Inventory(1, "failed", false, source, null, List.of(), List.of(),
                List.copyOf(checks), null, error);
    }
}
