package dev.jvmender.core;

import java.util.List;

/** Planning consumes frozen inputs only. A caller supplies policy separately from the requested target. */
@FunctionalInterface
public interface Planning {
    Plan plan(Inventory inventory, Target target, Catalog catalog, Policy policy);

    record Target(String artifact, String version, Integer jdk) {}

    record Catalog(int schemaVersion, String version, List<Candidate> candidates) {}

    record Candidate(String artifact, String version, String repository, boolean resolvable) {}

    record Policy(int schemaVersion, String version, List<String> allowedRepositories, boolean allowPrerelease,
                  boolean allowMajor, List<VersionRange> versionRanges, List<String> allowedPaths,
                  List<String> requiredModules, boolean requireSmokeTest) {}

    record VersionRange(String artifact, String minimum, String maximum) {}
}
