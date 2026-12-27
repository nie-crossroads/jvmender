package dev.jvmender.cli;

import dev.jvmender.core.ChildProcess;
import dev.jvmender.core.Inventory;
import dev.jvmender.core.Inventory.Component;
import dev.jvmender.core.Inventory.Declaration;
import dev.jvmender.git.Sources;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class P1AcceptanceTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Path FIXTURES = Path.of("src/test/resources/fixtures");
    private static final Path EVIDENCE = Path.of("target/p1");
    @TempDir Path temp;

    @Test
    void p11LocalAndAuthorizedGitHaveEqualInventoriesAndLeaveSourcesUntouched() throws Exception {
        Path project = Files.createDirectory(temp.resolve("trusted A"));
        for (String name : List.of("pom.xml", "Dockerfile")) {
            String text = Files.readString(FIXTURES.resolve("A").resolve(name)).replace("\r\n", "\n");
            Files.writeString(project.resolve(name), text);
        }
        String before = Sources.digest(project);
        // Only this disposable synthetic repository receives a commit, never the project under test.
        git(project, "init", "--quiet", "--template=", "-b", "main");
        git(project, "add", "--", "pom.xml", "Dockerfile");
        git(project, "commit", "-qm", "fixture A v1");
        String sha = git(project, "rev-parse", "HEAD");
        String uri = project.toUri().toASCIIString();
        var local = invoke("1.1-local", 0, "--repo", project.toString());
        var remote = invoke("1.1-git", 0, "--repo", uri, "--allow-repo", uri, "--ref", "main");
        var repeated = invoke("1.1-git-repeat", 0, "--repo", uri, "--allow-repo", uri, "--ref", sha);
        var again = invoke("1.1-local-repeat", 0, "--repo", project.toString(), "--ref", sha);
        for (var result : List.of(local, remote, repeated, again)) {
            assertEquals(sha, result.source().commit());
            assertEquals(local.source().repository(), result.source().repository());
            assertEquals(before, result.source().contentSha256());
            assertEquals(local.build(), result.build());
            assertEquals(local.modules(), result.modules());
            assertEquals(local.resolvedVersions(), result.resolvedVersions());
            assertEquals(local.source().profiles(), result.source().profiles());
        }
        assertEquals(1, local.modules().size());
        assertEquals("17", local.modules().getFirst().compileTarget());
        assertEquals("unknown", local.modules().getFirst().testJdk());
        assertEquals("eclipse-temurin:21.0.5_11-jre", local.modules().getFirst().runtime());
        assertEquals(1, local.resolvedVersions().stream().filter(c -> c.scope().equals("compile")).count());
        var dependency = component(local, ".", "org.jspecify:jspecify:jar");
        assertEquals("org.jspecify:jspecify:jar", dependency.artifact());
        assertEquals("1.0.0", dependency.version());
        assertTrue(dependency.direct());
        assertEquals("compile", dependency.scope());
        assertEquals("${annotations.version}", dependency.managedBy().getFirst().raw());
        assertEquals(new Declaration("property", "pom.xml", "fixture:single:1",
                "project/properties/annotations.version", 8, "1.0.0"), dependency.managedBy().getLast());
        assertEquals("", git(project, "status", "--porcelain"));
        Path after = Files.createDirectory(temp.resolve("after"));
        Files.copy(project.resolve("pom.xml"), after.resolve("pom.xml"));
        Files.copy(project.resolve("Dockerfile"), after.resolve("Dockerfile"));
        assertEquals(before, Sources.digest(after));
        Files.writeString(EVIDENCE.resolve("1.1-compare.json"), JSON.writeValueAsString(Map.of(
                "commit", sha, "before", before, "after", Sources.digest(after), "equal", true, "runs", 4)));

        Files.writeString(project.resolve("pom.xml"), "uncommitted");
        assertEquals("DIRTY_WORKTREE", invoke("dirty", 5, "--repo", project.toString()).error().code());
        assertEquals("uncommitted", Files.readString(project.resolve("pom.xml")));
    }

    @Test
    void p12EveryModuleVersionScopeAndPathMatchesBothProfiles() throws Exception {
        Path fixture = FIXTURES.resolve("B");
        String before = Sources.digest(fixture);
        var expected = Files.readAllLines(Path.of("src/test/resources/expected/B.tsv")).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#")).toList();
        for (String profile : List.of("dev", "prod")) {
            var result = invoke("1.2-" + profile, 0, "--repo", fixture.toString(), "--profile", profile);
            assertEquals(before, result.source().contentSha256());
            assertEquals(List.of(".", "api", "worker"), result.modules().stream().map(Inventory.Module::path).toList());
            assertEquals("17", result.modules().getLast().testJdk());
            assertEquals("surefire.jdkToolchain.version", result.modules().getLast().testEvidence());
            for (var module : result.modules()) {
                assertEquals("11", module.compileTarget());
                assertEquals("unknown", module.runtime());
                assertEquals(List.of(profile), module.activeProfiles());
            }
            assertEquals(expected.size(), result.resolvedVersions().size());
            for (String line : expected) {
                String[] fields = line.split("\\s+");
                Component c = component(result, fields[0], fields[1] + ":jar");
                assertEquals(fields[profile.equals("dev") ? 2 : 3], c.version());
                assertEquals(fields[4], c.scope());
                assertEquals(Boolean.parseBoolean(fields[5]), c.direct());
                assertEquals(Set.of(fields[6].split(",")), c.paths().stream()
                        .map(path -> path.stream().map(item -> item.split(":")[1]).collect(Collectors.joining("/")))
                        .collect(Collectors.toSet()));
                assertFalse(c.managedBy().isEmpty());
                for (var path : c.paths()) assertEquals(c.artifact() + ":" + c.version(), path.getLast());
            }
            var api = component(result, "api", "org.slf4j:slf4j-api:jar");
            assertEquals("parent", api.managedBy().getFirst().kind());
            assertEquals("pom.xml", api.managedBy().getFirst().file());
            assertEquals("project/profiles/profile[" + profile + "]/properties/logging.version",
                    api.managedBy().getLast().locator());
            assertEquals(api.version(), api.managedBy().getLast().raw());
            var worker = component(result, "worker", "org.slf4j:slf4j-api:jar");
            assertEquals("worker/pom.xml", worker.managedBy().getLast().file());
            assertEquals("2.0.20", worker.managedBy().getLast().raw());
            var junit = component(result, "api", "org.junit.jupiter:junit-jupiter-api:jar");
            assertEquals(List.of("bom", "import", "property"), junit.managedBy().stream().map(Declaration::kind).toList());
            assertEquals("org.junit:junit-bom:6.0.3", junit.managedBy().getFirst().model());
            assertEquals("project/properties/junit.version", junit.managedBy().getLast().locator());
            assertEquals("duplicate", component(result, "api", "org.jspecify:jspecify:jar").omitted().getFirst().reason());
        }
        assertEquals(before, Sources.digest(fixture));
    }

    @Test
    void p13FailClosedForMissingDependencyJdkAndUnauthorizedRepository() throws Exception {
        var dependency = invoke("1.3-dependency", 5, "--repo", FIXTURES.resolve("D").toString());
        assertEquals("DEPENDENCY_MISSING", dependency.error().code());
        assertEquals("private-client", dependency.error().module());
        assertTrue(dependency.error().message().contains("fixture.private:missing:1.0.0"));
        var jdk = invoke("1.3-jdk", 5, "--repo", FIXTURES.resolve("A").toString(),
                "--java-home", temp.resolve("missing-FAKE_MARKER").toString());
        assertEquals("JDK_MISSING", jdk.error().code());
        assertEquals(".", jdk.error().module());
        var denied = invoke("1.3-denied", 5, "--repo", "https://example.invalid/FAKE_MARKER.git",
                "--allow-repo", "https://example.invalid/other.git");
        assertEquals("REPOSITORY_DENIED", denied.error().code());
        assertNull(denied.source());
        assertEquals(List.of("source"), denied.checks().stream().map(Inventory.Check::name).toList());
    }

    @Test
    void invalidRequestsAndUnknownProfilesNeverSilentlyAnalyzeDefaults() throws Exception {
        assertEquals("INVALID_REQUEST", invoke("bad-args", 2, "--bad-FAKE_MARKER").error().code());
        var profile = invoke("unknown-profile", 5, "--repo", FIXTURES.resolve("A").toString(), "--profile", "absent");
        assertEquals("PROFILE_MISSING", profile.error().code());
    }

    private static Component component(Inventory result, String module, String artifact) {
        return result.resolvedVersions().stream().filter(c -> c.module().equals(module)
                && c.artifact().equals(artifact)).findFirst().orElseThrow();
    }

    private static Inventory invoke(String name, int exit, String... args) throws Exception {
        var command = new ArrayList<>(List.of("analyze"));
        if ("offline=true".equals(System.getProperty("fixtures.mode")) || name.equals("1.3-dependency")) {
            command.add("--offline");
        }
        command.addAll(List.of(args));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int code = Jvmender.run(command.toArray(String[]::new), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        String json = out.toString(StandardCharsets.UTF_8);
        String summary = err.toString(StandardCharsets.UTF_8);
        assertFalse((json + summary).contains("FAKE_MARKER"));
        assertFalse((json + summary).contains("jvmender-"));
        assertEquals(1, json.lines().count());
        Inventory result = JSON.readValue(json, Inventory.class);
        assertEquals(1, result.schemaVersion());
        assertNull(result.patchRef());
        assertEquals(exit, code, summary);
        assertEquals(exit == 0, result.complete());
        if (code != 0) {
            assertEquals("failed", result.status());
            assertTrue(result.modules().isEmpty());
            assertTrue(result.resolvedVersions().isEmpty());
            assertTrue(summary.contains(result.error().code()));
        } else {
            assertEquals("analyzed", result.status());
            assertTrue(summary.contains("分析完成"));
            assertEquals(command.contains("--offline"), result.build().offline());
        }
        Files.createDirectories(EVIDENCE);
        Files.writeString(EVIDENCE.resolve(name + ".json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        Files.writeString(EVIDENCE.resolve(name + ".txt"), "exit=" + code + "\n" + summary);
        return result;
    }

    static String git(Path directory, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-c", "core.autocrlf=false", "-c", "core.hooksPath=/dev/null",
                "-c", "commit.gpgSign=false", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid"));
        command.addAll(List.of(args));
        var output = ChildProcess.run(directory, command, Map.of("GIT_CONFIG_NOSYSTEM", "1", "GIT_CONFIG_GLOBAL",
                        System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null",
                        "GIT_AUTHOR_DATE", "2025-01-01T00:00:00Z", "GIT_COMMITTER_DATE", "2025-01-01T00:00:00Z"),
                Duration.ofSeconds(20));
        assertEquals(0, output.exit(), "临时 Git 样例生成失败 " + args[0]);
        return output.text().strip();
    }
}
