package dev.jvmender.planner;

import dev.jvmender.core.Plan;
import tools.jackson.databind.json.JsonMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Canonical JSON v1. Sort sets, but not steps, control chains or edges within a dependency path. */
public final class PlanDigests {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Set<String> UNORDERED = Set.of("modules", "resolvedVersions", "profiles", "activeProfiles",
            "paths", "omitted", "checks", "evidence", "rules", "files", "candidates", "allowedRepositories",
            "versionRanges", "allowedPaths", "requiredModules", "ruleIds", "dependsOn");

    private PlanDigests() {}

    public static String planDigest(Plan plan) {
        return digest(plan);
    }

    public static String digest(Object value) {
        Object canonical = normalize(JSON.convertValue(value, Object.class), "");
        try {
            var sha256 = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha256.digest(JSON.writeValueAsBytes(canonical)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Object normalize(Object value, String field) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>();
            map.forEach((key, element) -> {
                String name = key.toString();
                if (!name.equals("durationMs") && !name.equals("planDigest") && !name.equals("planId")) {
                    sorted.put(name, normalize(element, name));
                }
            });
            return sorted;
        }
        if (value instanceof List<?> list) {
            var values = list.stream().map(item -> normalize(item, "")).toList();
            if (!UNORDERED.contains(field)) return values;
            return values.stream().sorted(Comparator.comparing(JSON::writeValueAsString)).toList();
        }
        return value;
    }
}
