package dev.jvmender.planner;

import dev.jvmender.core.Inventory;
import dev.jvmender.core.Inventory.Declaration;
import dev.jvmender.core.Plan.Change;
import dev.jvmender.core.Planning.Catalog;
import dev.jvmender.core.Planning.Target;
import dev.jvmender.planner.UpgradePlanner.Draft;
import org.apache.maven.artifact.versioning.ComparableVersion;

import java.util.*;

import static dev.jvmender.planner.Rules.*;
import static dev.jvmender.planner.UpgradePlanner.*;

/** A deliberately bounded, evidence-driven Spring Boot 2.5 → 2.7 → Java 17 → 3.5 route. */
final class BootMigration {
    private static final String BOM = "org.springframework.boot:spring-boot-dependencies";

    private BootMigration() {}

    static void plan(Draft draft) {
        if (draft.inventory.modules().size() != 1) {
            throw blocked("BOOT_MODULE_SCOPE", CONTROL, ".", "跨框架规则目前仅覆盖单模块服务。",
                    "先核对各模块的 parent、插件和运行时约束。");
        }
        var module = draft.inventory.modules().getFirst();
        String path = module.path();
        var parent = one(module, "bootParent");
        var plugin = one(module, "bootPlugin");
        String from = parent.raw();
        var aligned = new TreeSet<String>();
        aligned.add(BOM);
        var components = draft.inventory.resolvedVersions().stream()
                .filter(c -> c.artifact().startsWith("org.springframework.boot:"))
                .sorted(Comparator.comparing(Inventory.Component::artifact)).toList();
        for (var component : components) {
            var coordinate = component.artifact();
            aligned.add(coordinate.substring(0, coordinate.indexOf(':', coordinate.indexOf(':') + 1)));
        }
        String target = alignedTarget(draft, path, from, aligned);
        int jdk = draft.requested.jdk() == null ? 17 : draft.requested.jdk();
        if (target.startsWith("3.") && jdk < 17) {
            throw blocked("JDK_BOOT_CONFLICT", BOOT3, path, "JDK " + jdk + " 低于 Spring Boot " + target + " 要求的 Java 17。",
                    "选择 JDK 17 并保留 Boot 目标。", "保留原 JDK，单独评估兼容的 Boot 2.x 目标。");
        }
        if (!target.matches("3\\.5\\.[0-9]+") || jdk != 17) {
            throw blocked("COMPATIBILITY_UNKNOWN", BOOT3, path, "缺少该 Boot 与 JDK 组合的迁移规则。",
                    "选择已覆盖的 Boot 3.5.x 与 JDK 17，或人工复核。");
        }
        if (module.evidence().stream().anyMatch(d -> d.kind().equals("javaParseError"))) {
            throw blocked("JAVA_EVIDENCE_INCOMPLETE", JAKARTA, path, "存在未能解析的 Java 文件，无法确认 API 迁移范围。",
                    "核对源码编码和语法后重新分析。");
        }
        if (!from.equals(plugin.raw()) || components.stream().noneMatch(c -> c.artifact().equals("org.springframework.boot:spring-boot:jar"))
                || components.stream().anyMatch(c -> !from.equals(c.version()))) {
            throw blocked("BOOT_ALIGNMENT", CONTROL, path, "无法确认生效的 Boot、parent 和插件版本一致。",
                    "检查插件覆盖、BOM 和实际依赖版本。");
        }
        if (draft.inventory.resolvedVersions().stream().anyMatch(c -> c.artifact().startsWith("org.springframework.cloud:"))) {
            throw blocked("CLOUD_RULE_MISSING", BOOT3, path, "检测到 Spring Cloud，尚无适用的兼容规则。",
                    "核对 Cloud 发布列车与 Boot 的兼容矩阵后补充规则。");
        }
        if (new ComparableVersion(draft.inventory.build().mavenVersion()).compareTo(new ComparableVersion("3.6.3")) < 0) {
            throw blocked("MAVEN_TOO_OLD", BOOT3, path, "目标要求 Maven 3.6.3 或更高。", "用 Maven 3.9.x 重新分析。");
        }

        var compile = one(module, "javaTarget");
        var test = one(module, "testJdk");
        var image = one(module, "runtime");
        if (!compile.raw().equals(module.compileTarget()) || !test.raw().equals(module.testJdk())
                || !image.raw().equals(module.runtime())) {
            throw blocked("TOOLCHAIN_CONFLICT", BOOT3, path, "工具链声明与生效值不一致。", "复核 profile 和工具链覆盖。");
        }
        draft.selected = new Target(BOOT, target, jdk);
        if (from.equals(target) && module.compileTarget().equals("17") && module.testJdk().equals("17")
                && module.runtime().equals("eclipse-temurin:17-jre") && module.evidence().stream()
                .noneMatch(d -> d.kind().equals("servletApi") || d.kind().equals("configKey"))) {
            draft.select(path, PLUGIN, from, target);
            return;
        }
        if (!from.matches("2\\.5\\.[0-9]+") || !Set.of("8", "1.8").contains(compile.raw())
                || !test.raw().equals("8") || !image.raw().equals("eclipse-temurin:8-jre")) {
            throw blocked("BASELINE_UNSUPPORTED", TRANSITION, path, "当前 Boot 或工具链不在已覆盖的过渡范围。",
                    "核对 Boot 2.5.x、编译与测试 JDK 8 及运行镜像，其他环境请人工确认。");
        }

        for (var component : components) {
            if (!controlledByParent(component, parent)) {
                throw blocked("BOOT_CONTROL_UNCERTAIN", CONTROL, path,
                        "无法确认 " + component.artifact() + " 会随 Boot parent 同步升级。",
                        "复核组件的显式版本、管理声明及额外 BOM，确认统一控制点。");
            }
        }
        draft.select(path, BOOT, from, BRIDGE, draft.catalog, aligned);
        draft.select(path, PLUGIN, from, BRIDGE);
        draft.select(path, PLUGIN, BRIDGE, target);
        draft.preconditions.add("确认可使用 JDK 8、JDK 17 和对应的测试工具链，固定目标镜像的发行商、构建号与摘要。");
        draft.preconditions.add("逐项核对 Spring Boot 3.0 至 3.5 各版本迁移说明和未覆盖的插件与配置。");
        var modules = List.of(path);
        draft.step("boot-2.7", modules, List.of(POLICY, TRANSITION),
                List.of(change(parent, from, BRIDGE), change(plugin, from, BRIDGE)),
                List.of("使用 JDK 8 构建并核对 parent、插件与生效 Boot 均为 " + BRIDGE + "。", "运行启动探针并记录过渡版的弃用警告。"));
        draft.step("jdk-17", modules, List.of(TRANSITION, BOOT3),
                List.of(change(compile, compile.raw(), "17"), change(test, test.raw(), "17"),
                        change(image, image.raw(), "eclipse-temurin:17-jre")),
                List.of("使用 JDK 17 运行 Maven，核对编译目标、Surefire 测试 JVM 和运行镜像。", "在 Boot 2.7.18 上运行启动探针。"));

        var changes = new ArrayList<Change>();
        changes.add(change(parent, BRIDGE, target));
        changes.add(change(plugin, BRIDGE, target));
        for (var d : module.evidence().stream().sorted(Comparator.comparing(Declaration::file)
                .thenComparingInt(Declaration::line).thenComparing(Declaration::locator)).toList()) {
            if (d.kind().equals("servletApi") && d.raw().startsWith("javax.servlet.")) {
                changes.add(change(d, d.raw(), "jakarta." + d.raw().substring("javax.".length())));
            }
            if (d.kind().equals("configKey") && d.raw().equals("server.max-http-header-size")) {
                changes.add(change(d, d.raw(), "server.max-http-request-header-size"));
            }
        }
        draft.step("boot-3", modules, List.of(POLICY, BOOT3, JAKARTA, SQL), changes, List.of(
                "核对 Boot、parent 和插件版本均为 " + target + "，重新解析所有依赖路径。",
                "检查 Servlet 的 Jakarta 类型，保留 javax.sql 等 JDK 引用。",
                "核对请求头上限和 Tomcat 响应头行为，执行服务启动及 HTTP 探针。"));
    }

    private static boolean controlledByParent(Inventory.Component component, Declaration parent) {
        var chain = component.managedBy();
        if (chain.size() != 2) return false;
        var source = chain.getFirst();
        var reference = chain.getLast();
        return "parent".equals(source.kind()) && (BOM + ":" + parent.raw()).equals(source.model())
                && "parentReference".equals(reference.kind()) && BOOT.equals(reference.model())
                && parent.file().equals(reference.file()) && parent.locator().equals(reference.locator())
                && parent.raw().equals(reference.raw());
    }

    private static String alignedTarget(Draft draft, String module, String current, Set<String> aligned) {
        String requested = draft.requested.version();
        if (!requested.endsWith(".x") && !requested.endsWith(".X")) {
            return draft.select(module, BOOT, current, requested, draft.catalog, aligned);
        }
        // A line can move to an earlier patch when the plugin is unavailable. An exact request never can.
        Set<String> plugins = new HashSet<>();
        for (var candidate : draft.catalog.candidates()) {
            if (!candidate.artifact().equals(PLUGIN) || !candidate.version().matches("3\\.5\\.[0-9]+")) continue;
            var single = new Catalog(1, draft.catalog.version(), List.of(candidate));
            if (CandidateSelector.select(PLUGIN, current, requested, single, draft.policy).code() == null) {
                plugins.add(candidate.version());
            }
        }
        var eligible = draft.catalog.candidates().stream()
                .filter(c -> BOOT.equals(c.artifact()) && plugins.contains(c.version())).toList();
        if (eligible.isEmpty()) {
            throw blocked("ALIGNED_CANDIDATE_MISSING", POLICY, module,
                    "目标版本线缺少策略允许且版本一致的 Boot parent 和 Maven 插件。",
                    "补充同一补丁版本的 parent 与插件候选快照。");
        }
        return draft.select(module, BOOT, current, requested, new Catalog(1, draft.catalog.version(), eligible), aligned);
    }

    private static Declaration one(Inventory.Module module, String kind) {
        var declarations = module.evidence().stream().filter(d -> d.kind().equals(kind)).toList();
        if (declarations.size() != 1) {
            throw blocked("EVIDENCE_MISSING", CONTROL, module.path(), "无法唯一定位 " + kind + " 声明。",
                    "重新分析源码，核对 parent、插件、编译、测试及 Dockerfile 的版本来源。");
        }
        return declarations.getFirst();
    }
}
