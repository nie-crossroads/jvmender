package dev.jvmender.cli;

import dev.jvmender.analyzer.MavenAnalyzer;
import dev.jvmender.core.*;
import dev.jvmender.engine.MigrationEngine;
import dev.jvmender.engine.UpgradeExecutor;
import dev.jvmender.git.Sources;
import dev.jvmender.runner.MavenRunner;
import picocli.CommandLine.*;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;

import static dev.jvmender.cli.PlanCommand.JSON;
import static dev.jvmender.cli.PlanCommand.snapshot;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

@Command(name = "apply", description = "确认执行指定计划。仅在独立副本构建，向新目录导出本地补丁与验证报告。")
final class ApplyCommand {
    @Mixin Jvmender.Analyze source;
    @Option(names = "--plan", required = true, description = "经审查的 plan JSON 文件")
    Path planFile;
    @Option(names = "--candidates", required = true, description = "规划时使用的固定候选快照")
    Path candidates;
    @Option(names = "--policy", required = true, description = "规划时使用的仓库策略")
    Path policy;
    @Option(names = "--target-java-home", description = "跨 JDK 迁移的目标 JDK，原工具链用 --java-home 指定")
    Path target;
    @Option(names = "--timeout-seconds", defaultValue = "300", description = "单次 Maven 子进程超时秒数，默认 300")
    long seconds;
    @Option(names = "--output", required = true, description = "源码树外的全新目录，父目录应已存在")
    Path output;

    int run(PrintStream out, PrintStream err) {
        Execution.Request request;
        Path destination;
        try {
            if (seconds < 1 || seconds > 86400 || source.repository.isBlank()) return invalid(out, err);
            destination = destination();
            var plan = snapshot(planFile, Plan.class);
            var catalog = snapshot(candidates, Planning.Catalog.class);
            var constraints = snapshot(policy, Planning.Policy.class);
            if (plan == null || catalog == null || constraints == null || plan.schemaVersion() != 1
                    || catalog.schemaVersion() != 1 || constraints.schemaVersion() != 1) return invalid(out, err);
            var input = new Analysis.Request(source.repository, source.ref,
                    source.profiles.stream().distinct().sorted().toList(), source.javaHome, source.offline);
            request = new Execution.Request(plan, catalog, constraints, input, target, Duration.ofSeconds(seconds));
        } catch (JacksonException | IOException | IllegalArgumentException e) {
            return invalid(out, err);
        }
        var execution = new UpgradeExecutor(new Sources(source.authorized), new MavenAnalyzer(request.timeout()),
                new MigrationEngine(), new MavenRunner());
        var result = execution.run(request);
        var report = result.validation();
        var json = JSON.writeValueAsString(report);
        try {
            // Reserve a fresh directory after all builds have stopped. Never merge with a previous success.
            if (!destination.equals(destination())) return invalid(out, err);
            export(destination, result, json);
        } catch (IOException | IllegalArgumentException e) {
            return error(out, err, "OUTPUT_FAILED", "无法完整导出结果，请检查目录权限并指定新的输出目录。", 5);
        }
        out.println(json);
        err.printf("执行结果 %s · %d 个阶段%n", report.status(), report.stages().size());
        for (var stage : report.stages()) {
            err.printf("  %s · %s", stage.id(), stage.status());
            if (stage.build() != null) {
                var build = stage.build();
                err.printf(" · 执行 %d，失败 %d，跳过 %d，探针 %s", build.tests(),
                        build.failures() + build.errors(), build.skipped(), build.probe());
                if (build.failure() != null) err.print(" · " + build.failure());
            }
            err.println();
        }
        if (report.error() == null) return 0;
        var failure = report.error();
        err.printf("[%s] %s · %s · %s%n", failure.code(), failure.stage(), failure.module(), failure.message());
        if ("review".equals(report.status())) return 3;
        return failure.retryable() ? 4 : 5;
    }

    private static void export(Path destination, Execution.Result result, String json) throws IOException {
        Path staging = Files.createTempDirectory(destination.getParent(), ".jvmender-report-");
        try {
            for (var entry : result.artifacts().entrySet()) {
                Files.write(staging.resolve(entry.getKey()), entry.getValue(), CREATE_NEW);
            }
            Files.writeString(staging.resolve("validation.json"), json, CREATE_NEW);
            Files.move(staging, destination);
        } catch (IOException e) {
            for (String name : result.artifacts().keySet()) Files.deleteIfExists(staging.resolve(name));
            Files.deleteIfExists(staging.resolve("validation.json"));
            Files.deleteIfExists(staging);
            throw e;
        }
    }

    private Path destination() throws IOException {
        Path location = output.toAbsolutePath().normalize();
        if (location.getParent() == null) throw new IllegalArgumentException();
        Path resolved = location.getParent().toRealPath().resolve(location.getFileName());
        if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException();
        String repo = source.repository;
        if (repo.startsWith("\\\\") || repo.startsWith("//")) throw new IllegalArgumentException();
        if (!repo.startsWith("https://")) {
            Path local;
            if (repo.startsWith("file:")) {
                var uri = URI.create(repo);
                if (!source.authorized.contains(repo) || uri.getAuthority() != null || uri.getPath() == null
                        || uri.getPath().startsWith("//") || uri.getPath().contains("\\")) throw new IllegalArgumentException();
                local = Path.of(uri);
            } else {
                local = Path.of(repo);
            }
            if (resolved.startsWith(local.toRealPath())) throw new IllegalArgumentException();
        }
        return resolved;
    }

    static int invalid(PrintStream out, PrintStream err) {
        return error(out, err, "INVALID_REQUEST", "请检查计划、快照、参数和输出目录，使用 jvmender apply --help 查看用法。", 2);
    }

    private static int error(PrintStream out, PrintStream err, String code, String message, int exit) {
        var problem = new Inventory.Problem(code, exit == 2 ? "input" : "output", false, ".", message);
        out.println(JSON.writeValueAsString(new Validation(1, "failed", null, null, null, null, null,
                List.of(), List.of(), List.of(), List.of(), null, null, problem)));
        err.printf("[%s] %s%n", code, message);
        return exit;
    }
}
