package dev.jvmender.planner;

import dev.jvmender.core.Inventory;
import dev.jvmender.core.Planning.*;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Reject malformed protocol data before including any of it in a report or deriving a control point. */
final class PlanningInputs {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.+-]{0,159}");
    private static final Pattern GA = Pattern.compile("[\\w.-]+:[\\w.-]+");

    private PlanningInputs() {}

    static void validate(Target request, Catalog catalog, Policy policy) {
        require(request != null && request.artifact() != null && GA.matcher(request.artifact()).matches());
        require(request.version() != null && request.version().matches("[0-9][0-9a-zA-Z._+-]{0,127}"));
        require(request.jdk() == null || (request.artifact().equals(Rules.BOOT) && request.jdk() > 0 && request.jdk() <= 99));
        require(catalog != null && catalog.schemaVersion() == 1 && id(catalog.version()) && catalog.candidates() != null);
        Set<List<String>> seen = new HashSet<>();
        for (var c : catalog.candidates()) {
            require(c != null && coordinate(c.artifact()) && CandidateSelector.fixed(c.version()) && id(c.repository()));
            require(seen.add(List.of(c.artifact(), c.version(), c.repository())));
        }
        require(policy != null && policy.schemaVersion() == 1 && id(policy.version()));
        require(policy.allowedRepositories() != null && policy.allowedRepositories().stream().allMatch(PlanningInputs::id));
        require(policy.allowedPaths() != null && policy.requiredModules() != null && policy.versionRanges() != null);
        for (String entry : policy.allowedPaths()) {
            require(entry != null && path(entry.endsWith("/") ? entry.substring(0, entry.length() - 1) : entry));
        }
        for (var module : policy.requiredModules()) require(".".equals(module) || path(module));
        for (var r : policy.versionRanges()) {
            require(r != null && coordinate(r.artifact()));
            require(r.minimum() == null || CandidateSelector.fixed(r.minimum()));
            require(r.maximum() == null || CandidateSelector.fixed(r.maximum()));
        }
    }

    static boolean usable(Inventory inv) {
        require(inv != null && inv.schemaVersion() == 1);
        if (!"analyzed".equals(inv.status()) || !inv.complete() || inv.error() != null || inv.patchRef() != null
                || inv.source() == null || inv.build() == null || inv.modules() == null || inv.modules().isEmpty()
                || inv.resolvedVersions() == null || inv.checks() == null || inv.checks().isEmpty()
                || inv.checks().stream().anyMatch(c -> c == null || !"passed".equals(c.status()))) return false;
        var checks = inv.checks().stream().map(Inventory.Check::name).toList();
        if (!checks.containsAll(List.of("source", "analyze"))) return false;
        var source = inv.source();
        require(source.contentSha256() != null && source.contentSha256().matches("[0-9a-f]{64}"));
        require(source.commit() == null || source.commit().matches("[0-9a-f]{40}|[0-9a-f]{64}"));
        require(".".equals(source.buildRoot()) || path(source.buildRoot()));
        require(source.ref() == null || source.ref().matches("[\\w./-]+"));
        require(source.profiles() != null && source.profiles().stream().allMatch(PlanningInputs::id));
        require(source.repository() != null);
        if (!source.repository().equals("local") && !source.repository().matches("file:sha256:[0-9a-f]{64}")) {
            var uri = URI.create(source.repository());
            require("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null);
        }
        require(id(inv.build().mavenVersion()) && id(inv.build().mavenJdk()) && inv.build().jdkVendor() != null
                && inv.build().jdkVendor().matches("[\\p{L}0-9 (),.+_/-]{1,128}"));
        var modules = new HashSet<String>();
        for (var m : inv.modules()) {
            require(m != null && (".".equals(m.path()) || path(m.path())) && modules.add(m.path()));
            require(m.coordinates() != null && m.coordinates().matches("[\\w.-]+:[\\w.-]+:[\\w.+-]+"));
            require(m.activeProfiles() != null && m.activeProfiles().stream().allMatch(PlanningInputs::id));
            require(id(m.compileTarget()) && id(m.testJdk()) && id(m.testEvidence()));
            require(m.runtime() != null && m.runtime().matches("[\\w.+/-]+(:[\\w.+-]+)?")
                    && Set.of("unknown", "Dockerfile:FROM").contains(String.valueOf(m.runtimeEvidence())));
            for (var d : m.evidence()) {
                require(d != null && path(d.file()) && d.line() > 0 && id(d.kind()));
                require(modelReference(d) ? coordinate(d.model()) : m.coordinates().equals(d.model()));
                require(locator(d.locator()) && validEvidence(d));
            }
        }
        var seen = new HashSet<List<String>>();
        for (var c : inv.resolvedVersions()) {
            require(c != null && modules.contains(c.module()) && c.artifact() != null
                    && c.artifact().matches("[\\w.+-]+(:[\\w.+-]+){2,3}") && id(c.version()) && id(c.scope()));
            if (!seen.add(List.of(c.module(), c.artifact())) || c.paths() == null || c.paths().isEmpty()
                    || c.managedBy() == null || c.managedBy().isEmpty()) return false;
            for (var chain : c.paths()) {
                if (chain == null || chain.isEmpty() || !(c.artifact() + ":" + c.version()).equals(chain.getLast())) return false;
            }
            for (var d : c.managedBy()) {
                require(d != null && id(d.kind()) && locator(d.locator()));
                if (d.file() != null) require(path(d.file()) && d.line() > 0);
            }
        }
        return true;
    }

    static boolean allowed(String file, Policy policy) {
        return policy.allowedPaths().stream().anyMatch(p -> p.endsWith("/") ? file.startsWith(p) : file.equals(p));
    }

    private static boolean path(String value) {
        if (value == null || value.isBlank() || value.contains("\\") || value.contains(":")
                || value.chars().anyMatch(Character::isISOControl)) return false;
        for (String segment : value.split("/", -1)) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..")
                    || segment.equalsIgnoreCase(".git") || segment.equalsIgnoreCase(".local")) return false;
        }
        return true;
    }

    private static boolean locator(String value) {
        return value != null && value.matches("[\\w.$:*/+{}\\[\\]-]{1,1024}") && !value.contains("://");
    }

    static boolean modelReference(Inventory.Declaration d) {
        return d.kind().equals("parentVersion") || d.kind().equals("bomVersion");
    }

    private static boolean modelLocator(Inventory.Declaration d) {
        if (d.locator().matches("project/(profiles/profile\\[[\\w.+-]+]/)?properties/[\\w.-]+")) return true;
        if (d.kind().equals("parentVersion")) return d.locator().equals("project/parent/version");
        String locator = d.locator().replaceFirst("^project/profiles/profile\\[[\\w.+-]+]/", "project/");
        return locator.equals("project/dependencyManagement/dependencies/dependency[" + d.model() + "]/version");
    }

    private static boolean validEvidence(Inventory.Declaration d) {
        if (d.raw() == null || d.raw().length() > 256) return false;
        return switch (d.kind()) {
            case "parentVersion", "bomVersion" -> d.raw().matches("[0-9][\\w.+-]{0,127}") && modelLocator(d);
            case "bootParent", "bootPlugin" -> CandidateSelector.fixed(d.raw());
            case "javaTarget", "testJdk" -> d.raw().matches("(1\\.)?[0-9]{1,2}");
            case "servletApi", "sqlApi" -> d.raw().startsWith(d.kind().equals("servletApi") ? "javax.servlet." : "javax.sql.")
                    && d.raw().matches("javax\\.(servlet|sql)\\.[\\w.$*]+")
                    && d.locator().equals("type[" + d.raw() + "]");
            case "configKey" -> d.raw().equals("server.max-http-header-size") && d.raw().equals(d.locator());
            case "runtime" -> d.raw().matches("[\\w./+-]+:[0-9][\\w.+-]*");
            case "javaParseError" -> d.raw().equals("unparsed");
            default -> false;
        };
    }

    static boolean coordinate(String value) {
        return value != null && GA.matcher(value).matches();
    }

    private static boolean id(String s) {
        return s != null && IDENTIFIER.matcher(s).matches();
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("Invalid planning input");
    }
}
