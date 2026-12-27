package dev.jvmender.core;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Local execution protocol. Source access and the toolchain are supplied by the caller, never by a plan. */
public interface Execution {
    Result run(Request request);

    record Request(Plan plan, Planning.Catalog catalog, Planning.Policy policy, Analysis.Request source,
                   Path targetJavaHome, Duration timeout) {}

    record Result(Validation validation, Map<String, byte[]> artifacts) {}

    @FunctionalInterface
    interface Rewriter {
        void rewrite(Path root, Plan.Step step) throws IOException, Analysis.Failure;
    }

    @FunctionalInterface
    interface Builder {
        Build build(Path root, Analysis.Request request, Duration timeout, boolean smoke)
                throws IOException, Analysis.Failure;
    }

    /** tests excludes skipped cases. Test identifiers preserve multiplicity without exposing parameters. */
    record Build(String command, int exit, String failure, String module, int tests, int skipped, int failures,
                 int errors, List<String> passedTests, List<String> testJdks, String probe,
                 String probeEvidence, long deprecationLines) {}
}
