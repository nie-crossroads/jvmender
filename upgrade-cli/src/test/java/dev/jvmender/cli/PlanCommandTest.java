package dev.jvmender.cli;

import dev.jvmender.core.Inventory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class PlanCommandTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Path INPUTS = Path.of("src/test/resources/planning");
    private static final String TARGET = "org.jspecify:jspecify:1.0.1";
    @TempDir Path temp;
    private Path inventory;
    private Path catalog;
    private Path policy;
    private List<String> arguments;

    @BeforeEach
    void prepareInputs() throws Exception {
        var source = new Inventory.SourceSnapshot("local", null, null, "a".repeat(64), ".", List.of());
        var build = new Inventory.BuildContext("3.9.16", "25", "Oracle", true);
        var module = new Inventory.Module(".", "fixture:single:1", List.of(), "17",
                "unknown", "unknown", "unknown", "unknown");
        var reference = new Inventory.Declaration("direct", "pom.xml", module.coordinates(),
                "project/dependencies/dependency[org.jspecify:jspecify]/version", 14, "${annotations.version}");
        var property = new Inventory.Declaration("property", "pom.xml", module.coordinates(),
                "project/properties/annotations.version", 8, "1.0.0");
        var component = new Inventory.Component(".", "org.jspecify:jspecify:jar", "1.0.0", "compile", true,
                List.of(List.of("org.jspecify:jspecify:jar:1.0.0")), List.of(reference, property), List.of());
        var checks = List.of(new Inventory.Check("source", "passed", 1), new Inventory.Check("analyze", "passed", 2));
        var input = new Inventory(1, "analyzed", true, source, build, List.of(module), List.of(component), checks, null, null);
        inventory = Files.writeString(temp.resolve("FAKE_MARKER.json"), JSON.writeValueAsString(input));
        catalog = Files.copy(INPUTS.resolve("candidates.json"), temp.resolve("candidates.json"));
        policy = Files.copy(INPUTS.resolve("policy.json"), temp.resolve("policy.json"));
        arguments = List.of("plan", "--inventory", inventory.toString(), "--candidates", catalog.toString(),
                "--policy", policy.toString());
    }

    @Test
    void acceptsLegacyInventoryWithoutModuleEvidence() throws Exception {
        var document = read(inventory);
        ((ObjectNode) document.at("/modules/0")).remove("evidence");
        write(inventory, document);
        var result = plan(0);
        assertEquals("planned", result.path("status").asString());
        assertEquals("property", result.at("/steps/0/changes/0/kind").asString());
        assertEquals("1.0.1", result.at("/steps/0/changes/0/after").asString());
    }

    @Test
    void rejectsMissingOrConflictingOptions() {
        invoke(2, List.of("plan", "--inventory", inventory.toString()));
        invoke(2, arguments);
        for (String option : List.of("--spring-boot", "--jdk")) {
            var args = new ArrayList<>(arguments);
            args.addAll(List.of("--dependency", TARGET, option, option.equals("--jdk") ? "17" : "3.5.3"));
            invoke(2, args);
        }
    }

    @Test
    void rejectsUnsupportedSchemaInEveryInput() throws Exception {
        for (Path path : List.of(inventory, catalog, policy)) {
            var document = read(path);
            write(path, document.put("schemaVersion", 2));
            plan(2);
            write(path, document.put("schemaVersion", 1));
        }
    }

    @Test
    void rejectsTypeCoercionAndDuplicateKeys() throws Exception {
        String original = Files.readString(inventory);
        write(inventory, read(inventory).put("complete", "true"));
        plan(2);
        Files.writeString(inventory, "{\"schemaVersion\":1," + original.substring(1));
        plan(2);
        Files.writeString(inventory, original);
        write(policy, read(policy).put("allowMajor", "FAKE_MARKER"));
        plan(2);
    }

    @Test
    void rejectsUnsafeControlPathsAndSensitiveEvidence() throws Exception {
        var document = read(inventory);
        var control = (ObjectNode) document.at("/resolvedVersions/0/managedBy/1");
        for (String path : List.of("../FAKE_MARKER/pom.xml", "C:\\FAKE_MARKER\\pom.xml", ".local/FAKE_MARKER")) {
            control.put("file", path);
            write(inventory, document);
            plan(2);
        }
        control.put("file", "pom.xml");
        var module = (ObjectNode) document.at("/modules/0");
        module.putArray("evidence").addObject()
                .put("kind", "configKey").put("file", "src/main/resources/application.properties")
                .put("line", 1).put("model", "fixture:single:1").put("locator", "server.max-http-header-size")
                .put("raw", "server.max-http-header-size=FAKE_MARKER");
        write(inventory, document);
        plan(2);
    }

    @Test
    void requiresReviewForUnknownPolicyFields() throws Exception {
        write(policy, read(policy).put("unrecognized", "FAKE_MARKER"));
        assertReview("UNKNOWN_FIELD");
    }

    @Test
    void requiresReviewForIncompleteOrFailedAnalysis() throws Exception {
        var document = read(inventory);
        write(inventory, document.put("complete", false));
        assertReview("INVENTORY_INCOMPLETE");
        document.put("complete", true);
        ((ObjectNode) document.at("/checks/1")).put("status", "failed");
        write(inventory, document);
        assertReview("INVENTORY_INCOMPLETE");
    }

    private void assertReview(String code) {
        var result = plan(3);
        assertEquals("review", result.path("status").asString());
        assertEquals(code, result.at("/blockers/0/code").asString());
        assertTrue(result.path("steps").isArray() && result.path("steps").isEmpty());
        assertTrue(result.path("files").isArray() && result.path("files").isEmpty());
    }

    private static ObjectNode read(Path path) throws Exception {
        return JSON.readValue(Files.readString(path), ObjectNode.class);
    }

    private static void write(Path path, ObjectNode value) throws Exception {
        Files.writeString(path, JSON.writeValueAsString(value));
    }

    private JsonNode plan(int expected) {
        var args = new ArrayList<>(arguments);
        args.addAll(List.of("--dependency", TARGET));
        return invoke(expected, args);
    }

    private static JsonNode invoke(int expected, List<String> args) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int exit = Jvmender.run(args.toArray(String[]::new), new PrintStream(stdout, true, UTF_8),
                new PrintStream(stderr, true, UTF_8));
        String json = stdout.toString(UTF_8);
        String diagnostic = stderr.toString(UTF_8);
        assertFalse(json.contains("FAKE_MARKER"));
        assertFalse(diagnostic.contains("FAKE_MARKER"));
        assertFalse(diagnostic.isBlank());
        assertEquals(expected, exit, diagnostic);
        assertEquals(1, json.lines().count());
        JsonNode result = JSON.readTree(json);
        assertTrue(result.path("patchRef").isNull());
        if (exit == 2) {
            assertEquals("failed", result.path("status").asString());
            assertEquals("INVALID_REQUEST", result.at("/error/code").asString());
        }
        return result;
    }
}
