package dev.jvmender.cli;

import dev.jvmender.core.Inventory;
import dev.jvmender.core.Plan;
import dev.jvmender.core.Planning.*;
import dev.jvmender.planner.UpgradePlanner;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

@Command(name = "plan", description = "从清单和固定候选快照生成只读升级计划。请指定 --dependency 或 --spring-boot。")
final class PlanCommand {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(String.class, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    @Option(names = "--inventory", required = true, description = "analyze 命令生成的 JSON 清单")
    Path inventory;
    @Option(names = "--candidates", required = true, description = "固定候选快照 JSON")
    Path candidates;
    @Option(names = "--policy", required = true, description = "仓库策略 JSON")
    Path policy;
    @Option(names = "--dependency", description = "groupId:artifactId:版本，例如 org.jspecify:jspecify:1.0.1")
    String dependency;
    @Option(names = "--spring-boot", description = "指定精确版本或版本线，例如 3.5.3 或 3.5.x")
    String boot;
    @Option(names = "--jdk", description = "配合 --spring-boot 指定目标 JDK 主版本，Boot 3.5 默认 17")
    Integer jdk;

    private Target target() {
        if (dependency != null && boot == null && jdk == null) {
            int last = dependency.lastIndexOf(':');
            if (last > 0) return new Target(dependency.substring(0, last), dependency.substring(last + 1), null);
        }
        if (boot != null && dependency == null) {
            return new Target("org.springframework.boot:spring-boot-starter-parent", boot, jdk);
        }
        throw new IllegalArgumentException();
    }

    int run(PrintStream out, PrintStream err) {
        Plan plan;
        try {
            Target target = target();
            var source = JSON.readValue(read(inventory), Inventory.class);
            var catalog = JSON.readerFor(Catalog.class).with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .<Catalog>readValue(read(candidates));
            var constraints = JSON.readerFor(Policy.class).with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .<Policy>readValue(read(policy));
            plan = new UpgradePlanner().plan(source, target, catalog, constraints);
        } catch (UnrecognizedPropertyException e) {
            plan = UpgradePlanner.rejected("UNKNOWN_FIELD", "输入含未识别字段，无法确认约束是否完整。");
        } catch (JacksonException | IOException | IllegalArgumentException e) {
            return invalid(out, err);
        }
        out.println(JSON.writeValueAsString(plan));
        err.printf("计划 %s · %s · %d 步 · %d 个文件%n", plan.planId(), plan.status(),
                plan.steps().size(), plan.files().size());
        for (var step : plan.steps()) {
            err.printf("  %s · %s · %d 处改动%n", step.id(), String.join(", ", step.modules()), step.changes().size());
        }
        for (var blocker : plan.blockers()) {
            err.printf("[%s] %s %s%n", blocker.code(), blocker.reason(), String.join(" ", blocker.alternatives()));
        }
        return plan.status().equals("review") ? 3 : 0;
    }

    private static byte[] read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new IOException();
        return Files.readAllBytes(file);
    }

    static int invalid(PrintStream out, PrintStream err) {
        var error = new Inventory.Problem("INVALID_REQUEST", "input", false, ".",
                "请检查目标、清单、候选和策略的参数、JSON 类型及协议版本，使用 jvmender plan --help 查看用法。");
        out.println(JSON.writeValueAsString(Inventory.failed(null, List.of(), error)));
        err.println("[INVALID_REQUEST] " + error.message());
        return 2;
    }
}
