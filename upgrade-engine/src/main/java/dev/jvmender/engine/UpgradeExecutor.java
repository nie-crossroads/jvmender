package dev.jvmender.engine;

import dev.jvmender.core.*;
import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Inventory.*;
import dev.jvmender.core.Validation.*;
import dev.jvmender.planner.PlanDigests;
import dev.jvmender.planner.UpgradePlanner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static dev.jvmender.planner.PlanDigests.digest;

/** Reproduce the decision from fresh observations. No Maven process ever runs in the patch source tree. */
public final class UpgradeExecutor implements Execution {
    private final Analysis.SourceReader sources;
    private final Analysis.Analyzer analyzer;
    private final Rewriter rewriter;
    private final Builder builder;
    private final Planning planner = new UpgradePlanner();

    public UpgradeExecutor(Analysis.SourceReader sources, Analysis.Analyzer analyzer, Rewriter rewriter, Builder builder) {
        this.sources = sources;
        this.analyzer = analyzer;
        this.rewriter = rewriter;
        this.builder = builder;
    }

    @Override
    public Result run(Request request) {
        return new Run(request).execute();
    }

    private final class Run {
        private final Request request;
        private final Plan plan;
        private final List<Check> checks = new ArrayList<>();
        private final List<Stage> stages = new ArrayList<>();
        private final List<Mismatch> mismatches = new ArrayList<>();
        private final Map<String, byte[]> artifacts = new LinkedHashMap<>();
        private SourceSnapshot source;
        private Inventory latest;
        private String initialDigest;
        private String operation = "preflight";
        private long start = System.nanoTime();
        private boolean review;

        Run(Request request) {
            this.request = request;
            plan = request.plan();
        }

        Result execute() {
            byte[] patch;
            try (var workspace = new Workspace()) {
                preflight(workspace.path());
                Path original = workspace.path().resolve("source");
                latest = observe(original, source, request.source());
                initialDigest = digest(latest);
                var replay = planner.plan(latest, plan.requested(), request.catalog(), request.policy());
                compare("inventory", plan.inputs().inventoryDigest(), initialDigest);
                compare("replay", plan.planDigest(), replay.planDigest());
                if (!mismatches.isEmpty()) stale();
                next("baseline");
                stage(null, original, original, request.source());
                var toolchain = request.source();
                Path previous = original;
                for (var step : plan.steps()) {
                    next(step.id());
                    if (step.id().equals("jdk-17")) {
                        toolchain = new Analysis.Request(toolchain.repository(), toolchain.ref(), toolchain.profiles(),
                                request.targetJavaHome(), toolchain.offline());
                    }
                    var current = workspace.path().resolve("revision-" + stages.size());
                    SourceFiles.copySource(previous, current);
                    stage(step, previous, current, toolchain);
                    previous = current;
                }
                next("delivery");
                if (!SourceFiles.digest(original).equals(source.contentSha256())
                        || !SourceFiles.digest(previous).equals(latest.source().contentSha256())) {
                    throw new Failure("WORKSPACE_CHANGED", ".", "构建副本与验证记录不符，已停止交付。");
                }
                patch = Patches.diff(original, previous, plan.files());
                if ((patch.length == 0) != plan.status().equals("no_change")) {
                    throw new Failure("PATCH_MISMATCH", ".", "最终差异与计划不符。");
                }
            } catch (Failure e) {
                return failure(e);
            } catch (IOException | RuntimeException e) {
                return failure(new Failure("WORKSPACE_ERROR", ".", "无法读取、处理或清理临时副本，请检查项目结构与文件权限。"));
            }
            recordCheck("passed");
            if (patch.length == 0) return result("no_change", null, null);
            artifacts.put("upgrade.patch", patch);
            return result("verified", SourceFiles.sha256(patch), null);
        }

        private void preflight(Path workspace) throws Failure, IOException {
            String computed = PlanDigests.planDigest(plan);
            compare("planDigest", plan.planDigest(), computed);
            compare("planId", digest(plan.planId()), digest("plan-" + computed.substring(0, 24)));
            if (!mismatches.isEmpty()) stale();
            if (!Set.of("planned", "no_change").contains(plan.status()) || plan.inputs() == null
                    || plan.inputs().source() == null || plan.inputs().build() == null || plan.requested() == null) {
                review = true;
                throw new Failure("PLAN_BLOCKED", ".", "只有通过规划的计划才可以执行。");
            }
            var inputs = plan.inputs();
            compare("candidates", inputs.catalogDigest(), digest(request.catalog()));
            compare("policy", inputs.policyDigest(), digest(request.policy()));
            compare("profiles", digest(inputs.source().profiles()), digest(request.source().profiles()));
            compare("offline", digest(inputs.build().offline()), digest(request.source().offline()));
            if (!mismatches.isEmpty()) stale();
            source = sources.prepare(request.source(), workspace);
            compare("source", digest(inputs.source()), digest(source));
            compare("content", inputs.source().contentSha256(), source.contentSha256());
            if (!mismatches.isEmpty()) stale();
            if (plan.steps().stream().anyMatch(s -> s.id().equals("jdk-17"))) {
                Path target = request.targetJavaHome();
                String compiler = System.getProperty("os.name").startsWith("Windows") ? "javac.exe" : "javac";
                if (target == null || !Files.isRegularFile(target.resolve("bin").resolve(compiler))
                        || !Files.isRegularFile(target.resolve("release"))) {
                    throw new Failure("JDK_MISSING", ".", "迁移需要 JDK 17，请指定 --target-java-home。");
                }
                var release = new Properties();
                try (var in = Files.newInputStream(target.resolve("release"))) {
                    release.load(in);
                }
                if (!release.getProperty("JAVA_VERSION", "").replace("\"", "").split("[.+-]")[0].equals("17")) {
                    throw new Failure("TOOLCHAIN_MISMATCH", ".", "--target-java-home 应指向 JDK 17。");
                }
            }
        }

        private void compare(String field, String expected, String actual) {
            if (!actual.equals(expected)) {
                mismatches.add(new Mismatch(field, safeDigest(expected), actual));
            }
        }

        private void stale() throws Failure {
            review = true;
            throw new Failure("PLAN_STALE", ".", "计划、源码或执行环境已变化，请重新分析并生成计划。");
        }

        private void stage(Plan.Step step, Path previous, Path current, Analysis.Request toolchain)
                throws IOException, Failure {
            boolean baseline = step == null;
            String ref = null, hash = null;
            Inventory observed = null;
            Build build = null;
            List<Delta> changes = List.of();
            boolean passed = false;
            try {
                if (!baseline) {
                    var files = step.changes().stream().map(Plan.Change::file).distinct().sorted().toList();
                    rewriter.rewrite(current, step);
                    Verification.scope(previous, current, files);
                    var diff = Patches.diff(previous, current, files);
                    ref = "step-" + stages.size() + ".patch";
                    hash = SourceFiles.sha256(diff);
                    artifacts.put(ref, diff);

                    Path repeated = current.resolveSibling("repeat-" + stages.size());
                    SourceFiles.copySource(current, repeated);
                    rewriter.rewrite(repeated, step);
                    if (!SourceFiles.digest(current).equals(SourceFiles.digest(repeated))) {
                        artifacts.put("repeat-" + stages.size() + ".patch", Patches.diff(current, repeated, files));
                        throw new Failure("UNSTABLE_REWRITE", ".", "重复改写仍产生差异，已停止。");
                    }
                }
                var snapshot = baseline ? source : new SourceSnapshot(source.repository(), source.ref(), null,
                        SourceFiles.digest(current), source.buildRoot(), source.profiles());
                observed = baseline ? latest : observe(current, snapshot, toolchain);
                var prior = latest;
                latest = observed;
                if (!baseline) {
                    changes = Verification.changes(prior, observed);
                    Verification.dependencies(plan, step, request.policy(), prior, observed, changes);
                }

                boolean boot = plan.selected().jdk() != null;
                if (boot) Verification.boot(plan, operation, observed);
                if (stages.size() == plan.steps().size()) {
                    var replay = planner.plan(observed, plan.requested(), request.catalog(), request.policy());
                    if (!"no_change".equals(replay.status()) || !plan.selected().equals(replay.selected())) {
                        throw new Failure("TARGET_MISMATCH", ".", "重解析后未达到计划目标，或重复规划仍需改写。");
                    }
                }
                boolean smoke = boot || request.policy().requireSmokeTest();
                try (var directory = new Workspace()) {
                    Path buildRoot = directory.path().resolve("source");
                    SourceFiles.copySource(current, buildRoot);
                    build = builder.build(buildRoot, toolchain, request.timeout(), smoke);
                    unchanged(directory.path(), snapshot);
                }
                if (build.exit() != 0 || build.failure() != null || build.failures() + build.errors() > 0) {
                    review = baseline;
                    throw new Failure(baseline ? "BASELINE_FAILED" : "MIGRATION_FAILED", build.module(),
                            baseline ? "原始项目构建或测试失败，未执行改写。" : "迁移后构建或测试失败，已停止后续步骤。");
                }
                try {
                    Verification.tests(observed, build, baseline ? null : stages.getFirst().build(),
                            request.policy(), smoke, boot);
                } catch (Failure e) {
                    review = true;
                    throw e;
                }
                passed = true;
            } finally {
                stages.add(new Stage(operation, passed ? "passed" : "failed", ref, hash, observed, build, changes));
            }
        }

        private Inventory observe(Path current, SourceSnapshot snapshot, Analysis.Request toolchain)
                throws IOException, Failure {
            try (var directory = new Workspace()) {
                SourceFiles.copySource(current, directory.path().resolve("source"));
                var analysis = analyzer.analyze(toolchain, directory.path());
                unchanged(directory.path(), snapshot);
                return new Inventory(1, "analyzed", true, snapshot, analysis.build(), analysis.modules(),
                        analysis.components(), List.of(new Check("source", "passed", 0),
                        new Check("analyze", "passed", elapsed())), null, null);
            }
        }

        private void unchanged(Path directory, SourceSnapshot snapshot) throws Failure, IOException {
            Path after = directory.resolve("checked");
            SourceFiles.copySource(directory.resolve("source"), after);
            if (!SourceFiles.digest(after).equals(snapshot.contentSha256())) {
                throw new Failure("BUILD_CHANGED_SOURCE", ".", "构建改动了验证副本中的源码，不能确认补丁。");
            }
        }

        private void next(String name) {
            recordCheck("passed");
            operation = name;
            start = System.nanoTime();
        }

        private long elapsed() {
            return (System.nanoTime() - start) / 1_000_000;
        }

        private void recordCheck(String status) {
            checks.add(new Check(operation, status, elapsed()));
        }

        private Result failure(Failure e) {
            recordCheck("failed");
            var problem = new Problem(e.code, operation, e.retryable, e.module, e.getMessage());
            return result(review ? "review" : "failed", null, problem);
        }

        private Result result(String status, String patchDigest, Problem error) {
            checks.add(new Check("securityScan", "not_run", 0));
            String planDigest = safeDigest(plan.planDigest());
            String id = planDigest == null ? null : "plan-" + planDigest.substring(0, 24);
            var report = new Validation(1, status, id, planDigest, source, initialDigest,
                    latest == null ? null : digest(latest), latest == null ? List.of() : latest.resolvedVersions(),
                    List.copyOf(checks), List.copyOf(stages), List.copyOf(mismatches),
                    patchDigest == null ? null : "upgrade.patch", patchDigest, error);
            return new Result(report, Map.copyOf(artifacts));
        }
    }

    private static String safeDigest(String value) {
        return value != null && value.matches("[0-9a-f]{64}") ? value : null;
    }
}
