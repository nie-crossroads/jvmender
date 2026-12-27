package dev.jvmender.engine;

import dev.jvmender.core.*;
import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Inventory.Component;
import dev.jvmender.core.Inventory.Declaration;
import dev.jvmender.core.Validation.Delta;
import dev.jvmender.planner.UpgradePlanner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

final class Verification {
    private Verification() {}

    static void scope(Path before, Path after, List<String> expected) throws IOException, Failure {
        var left = files(before);
        var right = files(after);
        if (!left.equals(right)) throw scopeFailure();
        var actual = new TreeSet<String>();
        for (var file : left) {
            if (Files.mismatch(before.resolve(file), after.resolve(file)) != -1) actual.add(file);
        }
        if (actual.isEmpty() || !actual.equals(new TreeSet<>(expected))) throw scopeFailure();
    }

    private static Set<String> files(Path root) throws IOException, Failure {
        var result = new TreeSet<String>();
        try (var walk = Files.walk(root)) {
            for (var path : walk.toList()) {
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw scopeFailure();
                result.add(root.relativize(path).toString().replace('\\', '/'));
            }
        }
        return result;
    }

    private static Failure scopeFailure() {
        return new Failure("PATCH_SCOPE", ".", "实际变更的文件与计划不完全一致。");
    }

    private static Map<String, Component> components(Inventory inventory) {
        Map<String, Component> result = new TreeMap<>();
        for (var c : inventory.resolvedVersions()) result.put(c.module() + "\0" + c.artifact(), c);
        return result;
    }

    static List<Delta> changes(Inventory before, Inventory after) {
        var left = components(before);
        var right = components(after);
        var all = new TreeSet<>(left.keySet());
        all.addAll(right.keySet());
        var changes = new ArrayList<Delta>();
        for (var key : all) {
            var a = left.get(key);
            var b = right.get(key);
            if (a != null && b != null && a.version().equals(b.version()) && a.scope().equals(b.scope())
                    && a.direct() == b.direct()) continue;
            var c = a == null ? b : a;
            changes.add(new Delta(c.module(), c.artifact(), a == null ? null : a.version(), b == null ? null : b.version()));
        }
        return List.copyOf(changes);
    }

    static void dependencies(Plan plan, Plan.Step step, Planning.Policy policy, Inventory before,
                             Inventory after, List<Delta> changes) throws Failure {
        if (!before.modules().stream().map(Inventory.Module::path).toList()
                .equals(after.modules().stream().map(Inventory.Module::path).toList())) {
            throw new Failure("MODULE_CHANGED", ".", "构建模块发生变化，无法比较验证范围。");
        }
        String target = plan.selected().artifact();
        var left = components(before);
        var right = components(after);
        for (var change : changes) {
            String key = change.module() + "\0" + change.artifact();
            var a = left.get(key);
            var b = right.get(key);
            String ga = change.artifact().substring(0, change.artifact().indexOf(':', change.artifact().indexOf(':') + 1));
            // Approve only the selected coordinate or components proven to be controlled by the changed model.
            if (step.id().equals("jdk-17") || !step.modules().contains(change.module())
                    || a != null && b != null && (!a.scope().equals(b.scope()) || a.direct() != b.direct())
                    || !ga.equals(target) && (step.id().equals("dependency") || !controlled(a, target) || !controlled(b, target))
                    || b != null && !UpgradePlanner.allowedResolved(ga, change.before(), change.after(), policy)) {
                throw new Failure("DEPENDENCY_DRIFT", change.module(), "发生未获计划或策略允许的依赖变化，详见本步版本差异。");
            }
        }
        if (plan.selected().jdk() == null) {
            for (var resolution : plan.resolvedVersions()) {
                boolean effective = after.resolvedVersions().stream().anyMatch(c -> c.module().equals(resolution.module())
                        && c.artifact().startsWith(target + ":") && c.version().equals(resolution.target()));
                boolean reference = after.modules().stream().filter(m -> m.path().equals(resolution.module()))
                        .flatMap(m -> m.evidence().stream()).anyMatch(d -> Set.of("parentVersion", "bomVersion").contains(d.kind())
                                && target.equals(d.model()) && resolution.target().equals(d.raw()));
                if (!(step.id().equals("dependency") ? effective : reference)) {
                    throw new Failure("TARGET_MISMATCH", resolution.module(), "未确认控制声明或依赖的生效版本达到目标。");
                }
            }
        }
    }

    private static boolean controlled(Component c, String target) {
        return c == null || c.managedBy().stream().anyMatch(d -> d.kind().equals("parentReference") && target.equals(d.model())
                || d.kind().equals("import") && d.model() != null && d.model().startsWith(target + ":"));
    }

    static void boot(Plan plan, String stage, Inventory inventory) throws Failure {
        var module = inventory.modules().getFirst();
        boolean original = stage.equals("baseline") && !plan.steps().isEmpty();
        boolean bridge = stage.equals("boot-2.7") || stage.equals("jdk-17");
        String jdk = original || stage.equals("boot-2.7") ? "8" : "17";
        if (!major(inventory.build().mavenJdk()).equals(jdk) || !major(module.compileTarget()).equals(jdk)
                || !module.testJdk().equals(jdk) || !module.runtime().equals("eclipse-temurin:" + jdk + "-jre")) {
            throw new Failure("TOOLCHAIN_MISMATCH", ".", "Maven 运行 JDK、编译目标、测试工具链或镜像声明与本步不符。");
        }
        var expected = original ? evidence(plan.modules().getFirst(), "bootParent")
                : bridge ? evidenceAfter(plan.steps().getFirst(), "bootParent") : plan.selected().version();
        var boots = inventory.resolvedVersions().stream()
                .filter(c -> c.artifact().startsWith("org.springframework.boot:")).toList();
        if (!expected.equals(evidence(module, "bootParent")) || !expected.equals(evidence(module, "bootPlugin"))
                || boots.stream().noneMatch(c -> c.artifact().equals("org.springframework.boot:spring-boot:jar"))
                || boots.stream().anyMatch(c -> !c.version().equals(expected))) {
            throw new Failure("BOOT_MISMATCH", ".", "Boot parent、插件和生效组件未对齐到本步目标。");
        }
        var sql = plan.modules().getFirst().evidence().stream().filter(d -> d.kind().equals("sqlApi")).toList();
        if (!module.evidence().containsAll(sql)) {
            throw new Failure("SQL_API_CHANGED", ".", "迁移过程中丢失了原有的 javax.sql 引用。");
        }
    }

    private static String evidenceAfter(Plan.Step step, String kind) {
        return step.changes().stream().filter(c -> c.kind().equals(kind)).findFirst().orElseThrow().after();
    }

    private static String evidence(Inventory.Module module, String kind) throws Failure {
        var found = module.evidence().stream().filter(d -> d.kind().equals(kind)).map(Declaration::raw).toList();
        if (found.size() != 1) throw new Failure("BOOT_MISMATCH", module.path(), "缺少可核对的 Boot 版本证据。");
        return found.getFirst();
    }

    static void tests(Inventory observed, Execution.Build build, Execution.Build baseline,
                      Planning.Policy policy, boolean smoke, boolean boot) throws Failure {
        if (build.tests() == 0) throw new Failure("NO_TESTS", ".", "没有实际执行的测试，需人工复核。");
        if (build.skipped() > 0 || build.passedTests().size() != build.tests()) {
            throw new Failure("TEST_SKIPPED", ".", "存在跳过的测试或测试证据不完整。");
        }
        var modules = new HashSet<String>();
        for (var module : observed.modules()) modules.add(module.path());
        for (var test : build.passedTests()) {
            int separator = test.lastIndexOf('#');
            if (separator < 1 || !modules.contains(test.substring(0, separator))) {
                throw new Failure("TEST_REPORT_INVALID", ".", "测试报告不属于当前 Maven 构建的模块。");
            }
        }
        if (baseline != null) {
            var remaining = new HashMap<String, Integer>();
            for (var id : build.passedTests()) remaining.merge(id, 1, Integer::sum);
            for (var id : baseline.passedTests()) {
                if (remaining.merge(id, -1, Integer::sum) < 0) {
                    throw new Failure("TEST_REDUCED", id.substring(0, id.lastIndexOf('#')), "基线测试缺失，禁止交付。");
                }
            }
        }
        for (var module : policy.requiredModules()) {
            // An aggregator's test evidence comes from its reactor children.
            String prefix = module.equals(".") ? "" : module + "/";
            if (build.passedTests().stream().noneMatch(t -> t.startsWith(module + "#") || t.startsWith(prefix))) {
                throw new Failure("MODULE_UNTESTED", module, "必测模块没有测试结果。");
            }
        }
        if (boot && (build.testJdks().isEmpty() || build.testJdks().stream()
                .anyMatch(v -> !major(v).equals(major(observed.build().mavenJdk()))))) {
            throw new Failure("TEST_JDK_MISMATCH", ".", "实际测试 JVM 与本步工具链不符。");
        }
        if (smoke && (!"passed".equals(build.probe()) || build.probeEvidence() == null)) {
            throw new Failure("SMOKE_MISSING", ".", "没有取得所要求的启动与 HTTP 探针成功证据。");
        }
    }

    private static String major(String version) {
        return version.replaceFirst("^1\\.", "").split("[._+-]", 2)[0];
    }
}
