package dev.jvmender.planner;

import dev.jvmender.core.Planning.Candidate;
import dev.jvmender.core.Planning.Catalog;
import dev.jvmender.core.Planning.Policy;
import org.apache.maven.artifact.versioning.ComparableVersion;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Select from the supplied snapshot only. Maven precedence is not exact version identity. */
final class CandidateSelector {
    private static final Pattern LINE = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\.[xX]");
    private static final Pattern EXACT = Pattern.compile("[0-9]+(?:[._+-](?![xX](?:[._+-]|$))[a-zA-Z0-9]+)*");
    private static final Pattern PRERELEASE = Pattern.compile(
            "(?i)(?:[._+-]|\\d)(?:alpha|beta|milestone|preview|pre|dev|snapshot|rc|cr|ea|[abm])\\d*(?:[._+-]|$)"
                    + "|-\\d{8}\\.\\d{6}-\\d+$");

    record Selection(String version, String repository, String code, String reason, List<String> alternatives) {}

    private record Choice(String version, String repository, ComparableVersion order) {}

    private static final Comparator<Choice> BEST = Comparator.comparing(Choice::order).reversed()
            .thenComparing(Choice::version).thenComparing(Choice::repository);

    private CandidateSelector() {}

    static Selection select(String artifact, String current, String requested, Catalog catalog, Policy policy) {
        return select(artifact, current, requested, catalog, policy, Set.of());
    }

    static Selection select(String artifact, String current, String requested, Catalog catalog, Policy policy,
                            Set<String> aligned) {
        if (!fixed(current) || requested == null || requested.length() > 128) return invalidVersion();
        var line = LINE.matcher(requested);
        boolean ranged = line.matches();
        if (!ranged && !fixed(requested)) return invalidVersion();

        var choices = new ArrayList<Choice>();
        if (requested.equals(current)) {
            // The analyzed inventory already proves this exact version is present.
            choices.add(new Choice(current, null, new ComparableVersion(current)));
        } else {
            String prefix = ranged ? line.group(1) + "." : null;
            var allowed = new HashSet<>(policy.allowedRepositories());
            boolean matched = false;
            boolean authorized = false;
            for (Candidate candidate : catalog.candidates()) {
                if (!artifact.equals(candidate.artifact())) continue;
                String version = candidate.version();
                if (!fixed(version)) return invalidVersion();
                if (ranged ? !version.startsWith(prefix) : !version.equals(requested)) continue;
                matched = true;
                if (!allowed.contains(candidate.repository())) continue;
                authorized = true;
                if (candidate.resolvable()) {
                    choices.add(new Choice(version, candidate.repository(), new ComparableVersion(version)));
                }
            }
            if (!matched) return blocked("CANDIDATE_MISSING", "候选快照中没有符合目标的版本。",
                    "补充目标版本的候选快照，或明确选择其他目标。");
            if (!authorized) return blocked("REPOSITORY_DENIED", "目标候选均不在策略允许的仓库内。",
                    "在已授权仓库提供目标版本，或申请复核仓库策略。");
            if (choices.isEmpty()) return blocked("CANDIDATE_UNRESOLVABLE", "授权仓库中的目标候选均不可解析。",
                    "核对仓库访问权限并刷新候选快照。");
        }

        String reason = ranged ? "按 Maven 版本顺序选择目标版本线内策略允许的最高可解析版本。"
                : requested.equals(current) ? "清单中的实际版本已精确满足目标。" : "授权仓库可解析指定的精确版本。";
        return choose(artifact, current, policy, aligned, choices, reason);
    }

    static boolean allowedResolved(String artifact, String before, String after, Policy policy) {
        if (!PlanningInputs.coordinate(artifact) || !fixed(after) || before != null && !fixed(before)) return false;
        var choices = new ArrayList<Choice>();
        choices.add(new Choice(after, null, new ComparableVersion(after)));
        return choose(artifact, before, policy, Set.of(), choices, null).code() == null;
    }

    // The same version constraints apply to selected candidates and observed transitive changes.
    private static Selection choose(String artifact, String current, Policy policy, Set<String> aligned,
                                    List<Choice> choices, String reason) {
        ComparableVersion minimum = null;
        ComparableVersion maximum = null;
        for (var range : policy.versionRanges()) {
            if (!artifact.equals(range.artifact()) && !aligned.contains(range.artifact())) continue;
            if (range.minimum() != null) {
                if (!fixed(range.minimum())) return invalidVersion();
                var lower = new ComparableVersion(range.minimum());
                if (minimum == null || lower.compareTo(minimum) > 0) minimum = lower;
            }
            if (range.maximum() != null) {
                if (!fixed(range.maximum())) return invalidVersion();
                var upper = new ComparableVersion(range.maximum());
                if (maximum == null || upper.compareTo(maximum) < 0) maximum = upper;
            }
        }
        if (!policy.allowPrerelease()) {
            choices.removeIf(c -> PRERELEASE.matcher(c.version()).find());
            if (choices.isEmpty()) return blocked("PRERELEASE_DENIED", "策略禁止预发布版本。",
                    "选择正式发布版本，或申请复核预发布限制。");
        }
        if (current != null && !policy.allowMajor()) {
            String major = major(current);
            choices.removeIf(c -> !major(c.version()).equals(major));
            if (choices.isEmpty()) return blocked("MAJOR_DENIED", "策略禁止跨主版本升级。",
                    "选择当前主版本线，或申请复核跨主版本限制。");
        }
        var lower = minimum;
        var upper = maximum;
        choices.removeIf(c -> (lower != null && c.order().compareTo(lower) < 0)
                || (upper != null && c.order().compareTo(upper) > 0));
        if (choices.isEmpty()) {
            var coupled = policy.versionRanges().stream().map(r -> r.artifact())
                    .filter(aligned::contains).distinct().sorted().toList();
            String detail = coupled.isEmpty() ? "" : "还须满足同步升级组件 " + String.join("、", coupled) + " 的限制。";
            return blocked("VERSION_OUT_OF_RANGE", "目标不在策略允许的版本范围内。" + detail,
                    "选择范围内的目标，或复核各项版本上下界。");
        }
        if (current != null) {
            var baseline = new ComparableVersion(current);
            choices.removeIf(c -> c.order().compareTo(baseline) < 0);
            if (choices.isEmpty()) return blocked("DOWNGRADE_DENIED", "可选目标均低于当前版本。",
                    "保留现状，或补充不低于当前版本的候选。");
        }

        var winner = choices.stream().min(BEST).orElseThrow();
        return new Selection(winner.version(), winner.repository(), null, reason, List.of());
    }

    static boolean fixed(String version) {
        return version != null && version.length() <= 128 && EXACT.matcher(version).matches();
    }

    private static String major(String version) {
        int i = 0;
        while (i < version.length() && Character.isDigit(version.charAt(i))) i++;
        return version.substring(0, i);
    }

    private static Selection invalidVersion() {
        return blocked("INVALID_VERSION", "版本号格式不受支持。",
                "请使用以数字开头的固定版本，目标还可使用 3.x 或 3.5.x 等版本线。");
    }

    private static Selection blocked(String code, String reason, String alternative) {
        return new Selection(null, null, code, reason, List.of(alternative));
    }
}
