package dev.jvmender.planner;

import dev.jvmender.core.Inventory;
import dev.jvmender.core.Plan;
import dev.jvmender.core.Plan.*;
import dev.jvmender.core.Planning;

import java.util.*;

import static dev.jvmender.planner.Rules.*;

/** Pure planning service. No workspace, Maven invocation, credentials or mutable version lookup. */
public final class UpgradePlanner implements Planning {
    /** Check an actual Maven resolution against the version policy. A new dependency has no baseline. */
    public static boolean allowedResolved(String artifact, String before, String after, Policy policy) {
        return CandidateSelector.allowedResolved(artifact, before, after, policy);
    }

    @Override
    public Plan plan(Inventory inventory, Target target, Catalog catalog, Policy policy) {
        PlanningInputs.validate(target, catalog, policy);
        if (!PlanningInputs.usable(inventory)) {
            return rejected("INVENTORY_INCOMPLETE", "清单未完整通过分析，请先重新分析。");
        }
        var draft = new Draft(inventory, target, catalog, policy);
        try {
            for (var required : policy.requiredModules().stream().sorted().toList()) {
                if (inventory.modules().stream().noneMatch(m -> m.path().equals(required))) {
                    throw blocked("MODULE_MISSING", POLICY, required, "清单缺少策略要求的模块。", "检查构建根目录和 profile。");
                }
            }
            if (BOOT.equals(target.artifact())) {
                BootMigration.plan(draft);
            } else {
                dependency(draft);
            }
            return draft.finish(null);
        } catch (Blocked failure) {
            return draft.finish(failure.blocker);
        }
    }

    /** Unknown policy fields and incomplete inventories cannot be projected into a trusted input snapshot. */
    public static Plan rejected(String code, String message) {
        var blocker = new Blocker(code, POLICY.id(), ".", message, List.of("核对输入协议，重新生成完整快照。"));
        return seal(new Plan(1, "review", null, null, null, null, null, List.of(), List.of(), List.of(POLICY),
                List.of(), List.of(), List.of(), List.of(blocker), List.of(new Check("inputs", "failed")),
                null, problem(blocker)));
    }

    private static void dependency(Draft draft) {
        String ga = draft.requested.artifact();
        var matches = draft.inventory.resolvedVersions().stream()
                .filter(c -> c.artifact().startsWith(ga + ":"))
                .sorted(Comparator.comparing(Inventory.Component::module).thenComparing(Inventory.Component::artifact))
                .toList();
        var references = draft.inventory.modules().stream()
                .filter(m -> m.evidence().stream().anyMatch(d -> PlanningInputs.modelReference(d) && ga.equals(d.model())))
                .sorted(Comparator.comparing(Inventory.Module::path)).toList();
        if (!references.isEmpty()) {
            if (!matches.isEmpty()) {
                throw blocked("AMBIGUOUS_ARTIFACT", CONTROL, ".", "同一坐标同时用作普通依赖和 POM 引用。",
                        "请分别核对两种声明的影响范围。");
            }
            modelReference(draft, references);
            return;
        }
        if (matches.isEmpty()) {
            throw blocked("DEPENDENCY_NOT_FOUND", CONTROL, ".", "清单中找不到目标依赖 " + ga, "检查坐标或启用正确的 profile。");
        }
        if (matches.stream().map(Inventory.Component::artifact).distinct().count() != 1) {
            throw blocked("AMBIGUOUS_ARTIFACT", CONTROL, ".", "同一坐标存在不同类型或分类器。", "明确目标制品后再规划。");
        }

        var controls = new LinkedHashSet<Change>();
        var affected = new TreeSet<String>();
        for (var c : matches) {
            String selected = draft.select(c.module(), ga, c.version(), draft.requested.version());
            draft.selected = new Target(ga, selected, null);
            if (selected.equals(c.version())) continue;
            rejectFramework(ga, c.module());
            var declarations = c.managedBy();
            var point = declarations.getLast();
            if (!localVersion(declarations, ga) || !c.version().equals(point.raw())) {
                throw blocked("CONTROL_UNCERTAIN", CONTROL, c.module(),
                        "无法把组件版本直接映射到可修改的本地声明。", "检查 BOM、父 POM、上游依赖或组合属性的版本映射。");
            }
            checkShared(draft.inventory, point, ga, c.module());
            controls.add(change(point, point.raw(), selected));
            affected.add(c.module());
        }
        if (!controls.isEmpty()) {
            draft.step("dependency", affected, List.of(POLICY, CONTROL), List.copyOf(controls),
                    List.of("重新解析全部引入路径，核对目标版本及无关组件差异。", "编译受影响模块。"));
        }
    }

    private static void modelReference(Draft draft, List<Inventory.Module> modules) {
        String ga = draft.requested.artifact();
        var controls = new LinkedHashSet<Change>();
        var affected = new TreeSet<String>();
        String role = null;
        for (var module : modules) {
            var references = module.evidence().stream()
                    .filter(d -> PlanningInputs.modelReference(d) && ga.equals(d.model())).toList();
            var point = references.getFirst();
            if (references.size() != 1 || role != null && !role.equals(point.kind())) {
                throw blocked("CONTROL_UNCERTAIN", CONTROL, module.path(), "无法唯一定位 " + ga + " 的引用方式。",
                        "核对重复导入或同时用作 parent 和 BOM 的声明。");
            }
            role = point.kind();
            String selected = draft.select(module.path(), ga, point.raw(), draft.requested.version());
            draft.selected = new Target(ga, selected, null);
            if (selected.equals(point.raw())) continue;
            rejectFramework(ga, module.path());
            checkShared(draft.inventory, point, ga, module.path());
            String kind = point.locator().contains("/properties/") ? "property"
                    : role.equals("parentVersion") ? "parentReference" : "import";
            controls.add(new Change(kind, point.file(), point.locator(), point.line(), point.raw(), selected));
            affected.add(module.path());
        }
        if (!controls.isEmpty()) {
            draft.step("pom-reference", affected, List.of(POLICY, CONTROL), List.copyOf(controls),
                    List.of("核对各模块生效的 parent 或导入 BOM 版本，重新解析被管理的依赖和所有传递路径。"));
        }
    }

    private static void rejectFramework(String ga, String module) {
        if (ga.startsWith("org.springframework.boot:") || ga.startsWith("org.springframework.cloud:")) {
            throw blocked("FRAMEWORK_TARGET_REQUIRED", CONTROL, module, "框架组件不能脱离兼容矩阵单独升级。",
                    "使用 --spring-boot 指定统一目标，或人工复核 Cloud 兼容性。");
        }
    }

    private static void checkShared(Inventory inventory, Inventory.Declaration point, String ga, String module) {
        for (var other : inventory.modules()) {
            if (other.evidence().stream().anyMatch(d -> !ga.equals(d.model()) && sameControl(point, d))) {
                throw blocked("SHARED_CONTROL", CONTROL, module, "同一控制点还用于其他构建声明。",
                        "核对共用属性的影响范围后再规划。");
            }
        }
        for (var other : inventory.resolvedVersions()) {
            if (other.artifact().startsWith(ga + ":")) continue;
            if (other.managedBy().stream().anyMatch(d -> d.kind().equals("upstream")
                    || d.kind().equals("import") && d.model() != null && d.model().startsWith(ga + ":")
                    || d.kind().equals("parentReference") && ga.equals(d.model()))) continue;
            if (other.managedBy().stream().anyMatch(d -> sameControl(point, d))) {
                throw blocked("SHARED_CONTROL", CONTROL, module,
                        "同一控制点也管理 " + other.module() + " 的 " + other.artifact() + "。",
                        "核对共用声明的影响范围后再规划。");
            }
        }
    }

    private static boolean sameControl(Inventory.Declaration a, Inventory.Declaration b) {
        return a.file().equals(b.file()) && a.locator().equals(b.locator());
    }

    private static boolean localVersion(List<Inventory.Declaration> chain, String ga) {
        var first = chain.getFirst();
        if (first.file() == null || !Set.of("direct", "parent", "management").contains(first.kind())
                || !first.locator().endsWith("/dependency[" + ga + "]/version")) return false;
        // A composite expression or an import cannot safely be replaced with the final component version.
        for (int i = 1; i < chain.size(); i++) {
            var next = chain.get(i);
            String expression = chain.get(i - 1).raw();
            if (!next.kind().equals("property") || next.file() == null || expression == null
                    || !expression.matches("\\$\\{[\\w.-]+}")) return false;
            if (!next.locator().endsWith("/properties/" + expression.substring(2, expression.length() - 1))) return false;
        }
        return true;
    }

    static Change change(Inventory.Declaration d, String before, String after) {
        return new Change(d.kind(), d.file(), d.locator(), d.line(), before, after);
    }

    static Blocked blocked(String code, Rule rule, String module, String reason, String... alternatives) {
        return new Blocked(new Blocker(code, rule.id(), module, reason, List.of(alternatives)));
    }

    static final class Blocked extends RuntimeException {
        final Blocker blocker;

        Blocked(Blocker blocker) {
            this.blocker = blocker;
        }
    }

    private static Inventory.Problem problem(Blocker blocker) {
        return new Inventory.Problem(blocker.code(), "plan", false, blocker.module(), blocker.reason());
    }

    private static Plan seal(Plan plan) {
        return plan.withDigest(PlanDigests.planDigest(plan));
    }

    /** All intermediate decisions are private until the whole request passes. */
    static final class Draft {
        final Inventory inventory;
        final Target requested;
        final Catalog catalog;
        final Policy policy;
        final List<Rule> rules;
        final List<Resolution> resolutions = new ArrayList<>();
        final List<Step> steps = new ArrayList<>();
        final List<String> preconditions = new ArrayList<>(List.of(
                "执行前复核源码、profile、环境、清单、策略、候选及规则摘要。", "先在原工具链上取得通过的基线与测试数量。"));
        Target selected;

        Draft(Inventory inventory, Target requested, Catalog catalog, Policy policy) {
            this.inventory = inventory;
            this.requested = requested;
            this.catalog = catalog;
            this.policy = policy;
            this.rules = BOOT.equals(requested.artifact()) ? ALL : List.of(POLICY, CONTROL);
        }

        String select(String module, String artifact, String current, String requestedVersion) {
            return select(module, artifact, current, requestedVersion, catalog, Set.of());
        }

        String select(String module, String artifact, String current, String requestedVersion, Catalog eligible,
                      Set<String> aligned) {
            var choice = CandidateSelector.select(artifact, current, requestedVersion, eligible, policy, aligned);
            if (choice.code() != null) {
                throw new Blocked(new Blocker(choice.code(), POLICY.id(), module,
                        artifact + " " + requestedVersion + "，" + choice.reason(), choice.alternatives()));
            }
            resolutions.add(new Resolution(module, artifact, current, choice.version(), choice.repository(), choice.reason()));
            return choice.version();
        }

        void step(String id, Collection<String> affected, List<Rule> applied, List<Change> changes, List<String> checks) {
            var modules = new TreeSet<>(affected);
            modules.addAll(policy.requiredModules());
            var verification = new ArrayList<>(checks);
            verification.add("运行本步所列模块的测试，核对测试数量与基线。");
            if (policy.requireSmokeTest()) verification.add("按仓库策略运行启动冒烟测试并保存结果。");
            for (var c : changes) {
                if (!PlanningInputs.allowed(c.file(), policy)) {
                    throw blocked("PATH_DENIED", POLICY, affected.iterator().next(),
                            "策略不允许修改 " + c.file() + " 中的 " + c.locator(), "复核文件授权范围或调整升级目标。");
                }
            }
            steps.add(new Step(id, steps.isEmpty() ? List.of() : List.of(steps.getLast().id()), List.copyOf(modules),
                    applied.stream().map(Rule::id).toList(), List.copyOf(changes), List.copyOf(verification)));
        }

        Plan finish(Blocker failure) {
            boolean review = failure != null;
            String status = review ? "review" : steps.isEmpty() ? "no_change" : "planned";
            var modules = inventory.modules().stream().sorted(Comparator.comparing(Inventory.Module::path)).toList();
            var inputs = new Inputs(inventory.source(), inventory.build(), PlanDigests.digest(inventory),
                    PlanDigests.digest(Map.of("build", inventory.build(), "profiles", inventory.source().profiles(),
                            "modules", modules)), catalog.version(), PlanDigests.digest(catalog),
                    policy.version(), PlanDigests.digest(policy), VERSION, PlanDigests.digest(Map.of("rules", rules)));
            var files = steps.stream().flatMap(s -> s.changes().stream()).map(Change::file).distinct().sorted().toList();
            var checks = List.of(new Check("inventory", "passed"), new Check("planning", review ? "failed" : "passed"));
            return seal(new Plan(1, status, null, null, inputs, requested, review ? null : selected, modules,
                    review ? List.of() : List.copyOf(resolutions), rules, review || steps.isEmpty() ? List.of() : List.copyOf(preconditions),
                    review ? List.of() : List.copyOf(steps), review ? List.of() : files,
                    review ? List.of(failure) : List.of(), checks, null, review ? problem(failure) : null));
        }
    }
}
