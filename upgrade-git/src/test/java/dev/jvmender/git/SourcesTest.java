package dev.jvmender.git;

import dev.jvmender.core.Analysis;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SourcesTest {
    @TempDir Path temp;

    @Test
    void rejectsUnauthorizedRequestsBeforeAnyGitOrBuildCall() throws Exception {
        var git = new AtomicInteger();
        var maven = new AtomicInteger();
        var sources = new Sources(Set.of("https://example.invalid/team/one.git"), (directory, args) -> {
            git.incrementAndGet();
            return "";
        });
        var service = new Analysis(sources, (request, workspace) -> {
            maven.incrementAndGet();
            return fail("拒绝的请求进入了构建");
        });
        for (String repo : List.of("https://example.invalid/team/one.git/extra", "file:///unauthorized",
                "git@example.invalid:team/one.git", "//example.invalid/share")) {
            var result = service.run(new Analysis.Request(repo, "main", List.of(), null, true));
            assertEquals("REPOSITORY_DENIED", result.error().code());
        }
        assertEquals(0, git.get());
        assertEquals(0, maven.get());
        Files.writeString(Path.of("target/p1-denied-calls.txt"),
                "requests=4 git=" + git.get() + " maven=" + maven.get() + "\n");
    }

    @Test
    void denyBeforeCheckoutAndDoNotExposeCredentials() throws Exception {
        String granted = "https://example.invalid/team/one.git";
        String secret = "https://user:FAKE_MARKER@example.invalid/team/one.git";
        for (String request : List.of(granted + "/extra", secret)) {
            var sources = new Sources(Set.of(granted, secret));
            var error = assertThrows(Analysis.Failure.class,
                    () -> sources.prepare(new Analysis.Request(request, "main", List.of(), null, true), temp));
            assertEquals(request.equals(secret) ? "INVALID_REPOSITORY" : "REPOSITORY_DENIED", error.code);
            assertFalse(error.getMessage().contains("FAKE_MARKER"));
            try (var files = Files.list(temp)) { assertEquals(0, files.count()); }
        }
    }

    @Test
    void excludesPrivateFilesAndHashesOnlyTheAnalyzedCopy() throws Exception {
        Path project = Files.createDirectory(temp.resolve("project"));
        Files.createDirectories(project.resolve(".local/secrets"));
        Files.writeString(project.resolve(".local/secrets/application-local.yml"), "FAKE_MARKER");
        Files.writeString(project.resolve(".env"), "FAKE_MARKER");
        Files.writeString(project.resolve("pom.xml"), "pom");
        Path workspace = Files.createDirectory(temp.resolve("workspace"));
        var snapshot = new Sources(Set.of()).prepare(
                new Analysis.Request(project.toString(), null, List.of(), null, true), workspace);
        Path copy = workspace.resolve("source");
        assertFalse(Files.exists(copy.resolve(".local")));
        assertFalse(Files.exists(copy.resolve(".env")));
        assertEquals(snapshot.contentSha256(), Sources.digest(copy));
        Files.writeString(copy.resolve("pom.xml"), "changed");
        assertNotEquals(snapshot.contentSha256(), Sources.digest(copy));
        assertEquals("pom", Files.readString(project.resolve("pom.xml")));
    }
}
