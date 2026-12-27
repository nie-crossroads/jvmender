package dev.jvmender.runner;

import dev.jvmender.analyzer.MavenLauncher;
import dev.jvmender.core.Analysis;
import dev.jvmender.core.ChildProcess;
import dev.jvmender.core.Execution;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;

/** Each invocation receives a private, fresh copy of one planned revision. */
public final class MavenRunner implements Execution.Builder {
    private static final Pattern MODULE = Pattern.compile("on project ([\\w.-]+):");
    private static final Pattern DEPRECATION = Pattern.compile("(?i)\\bdeprecat(?:ed|ion)\\b|已过时|已弃用");
    private static final Pattern MISSING = Pattern.compile(
            "DependencyResolutionException|PluginResolutionException|Could not resolve dependencies|"
                    + "artifacts could not be resolved|Non-resolvable (parent|import) POM");

    @Override
    public Execution.Build build(Path root, Analysis.Request request, Duration timeout, boolean smoke)
            throws IOException, Analysis.Failure {
        var launcher = new MavenLauncher(root, request);
        if (!TestReports.files(root).isEmpty()) {
            throw new Analysis.Failure("TEST_REPORT_STALE", ".", "副本内已存在测试报告，请使用干净副本重新验证。");
        }
        return summarize(root, launcher.verifyCommand(), launcher.verify(timeout), smoke);
    }

    static Execution.Build summarize(Path root, String command, ChildProcess.Output output, boolean smoke)
            throws IOException, Analysis.Failure {
        var reports = TestReports.read(root, smoke);
        // A project can ignore test failures in its POM. Never rely on Maven's exit code alone.
        String failure = null;
        String module = ".";
        if (reports.failedModule != null) {
            failure = "TEST_FAILED";
            module = reports.failedModule;
        } else if (output.exit() != 0) {
            var project = MODULE.matcher(output.text());
            if (project.find()) module = project.group(1);
            if (MISSING.matcher(output.text()).find()) failure = "DEPENDENCY_MISSING";
            else if (output.text().contains("Compilation failure") || output.text().contains("COMPILATION ERROR")) {
                failure = "COMPILATION_FAILED";
            } else {
                failure = "MAVEN_FAILED";
            }
        }
        long warnings = output.text().lines().filter(line -> DEPRECATION.matcher(line).find()).count();
        return new Execution.Build(command, output.exit(), failure, module, reports.passed.size() + reports.failures + reports.errors,
                reports.skipped, reports.failures, reports.errors, reports.passed.stream().sorted().toList(),
                reports.jdks.stream().toList(), reports.probe,
                "passed".equals(reports.probe) ? TestReports.PROBE_EVIDENCE : null, warnings);
    }
}
