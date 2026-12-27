package dev.jvmender.engine;

import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.ChildProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class PatchesTest {
    @TempDir Path temp;

    @Test
    void gitReplaysMixedLineEndingsAdjacentChangesAndMissingFinalNewlineWithoutAnIndex() throws Exception {
        var before = Files.createDirectory(temp.resolve("before"));
        var after = Files.createDirectory(temp.resolve("after"));
        var names = List.of("pom.xml", "子模块/pom.xml", "Dockerfile", "src/main/resources/application.properties");
        String source = "first\r\nsecond\r\n未改\nno-context\nsensitive=FAKE_MARKER\ncontext\nlast";
        write(before, names.get(0), source);
        write(after, names.get(0), source.replace("first", "1").replace("second", "2").replace("last", "3"));
        write(before, names.get(1), "parent\nold\nunchanged");
        write(after, names.get(1), "parent\nnew\nunchanged");
        write(before, names.get(2), "FROM eclipse-temurin:8-jre");
        write(after, names.get(2), "FROM eclipse-temurin:17-jre");
        write(before, names.get(3), "a=1\r\n");
        write(after, names.get(3), "a=2\r\n");

        byte[] bytes = Patches.diff(before, after, names);
        assertArrayEquals(bytes, Patches.diff(before, after, names.reversed()));
        assertEquals(source, Files.readString(before.resolve("pom.xml")));
        String patch = new String(bytes, UTF_8);
        assertFalse(patch.contains("FAKE_MARKER"));
        assertFalse(patch.contains("no-context"));
        assertTrue(patch.contains("\\ No newline at end of file"));
        assertTrue(patch.contains(" 未改\n"));
        assertTrue(patch.contains("-first\r\n-second\r\n+1\r\n+2\r\n"));

        var file = Files.write(temp.resolve("replay.patch"), bytes);
        var git = ChildProcess.run(before, List.of("git", "apply", file.toString()),
                Map.of("GIT_CEILING_DIRECTORIES", temp.toString(), "GIT_CONFIG_NOSYSTEM", "1",
                        "GIT_CONFIG_GLOBAL", System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null"),
                Duration.ofSeconds(20));
        assertEquals(0, git.exit(), "git apply 未能回放补丁");
        for (var path : names) {
            assertEquals(-1, Files.mismatch(before.resolve(path), after.resolve(path)), path);
        }
        assertFalse(Files.exists(before.resolve(".git")));
        assertEquals(0, Patches.diff(before, after, names).length);
        assertEquals(0, Patches.diff(before, after, List.of()).length);
    }

    @Test
    void credentialsOrMarkersInChangesAndContextAreNeverExported() throws Exception {
        var before = Files.createDirectory(temp.resolve("before"));
        var after = Files.createDirectory(temp.resolve("after"));
        for (var marker : List.of("FAKE_MARKER", "Authorization: Bearer dummy", "https://user:dummy@example.invalid",
                "db.password=example", "-----BEGIN RSA PRIVATE KEY-----", "api-key=example")) {
            write(before, "pom.xml", "v=1\n" + marker + "\n");
            write(after, "pom.xml", "v=2\n" + marker + "\n");
            var failure = assertThrows(Failure.class, () -> Patches.diff(before, after, List.of("pom.xml")));
            assertEquals("SENSITIVE_PATCH", failure.code);
            assertFalse(failure.getMessage().contains(marker));
        }
        write(before, "pom.xml", "v=1");
        write(after, "pom.xml", "v=2 FAKE_MARKER");
        assertEquals("SENSITIVE_PATCH", assertThrows(Failure.class,
                () -> Patches.diff(before, after, List.of("pom.xml"))).code);
    }

    @Test
    void unsafePathsBinariesAndStructuralChangesFailClosed() throws Exception {
        var before = Files.createDirectory(temp.resolve("before"));
        var after = Files.createDirectory(temp.resolve("after"));
        write(before, "pom.xml", "v=1\n");
        write(after, "pom.xml", "v=2\n");
        for (var name : List.of("../before/pom.xml", "pom.xml\n+++ b/bad", "a\\b", ".git/config",
                "/pom.xml", "C:/pom.xml", "x//pom.xml", "x/./pom.xml", "NUL", "missing")) {
            assertEquals("UNSAFE_PATH", assertThrows(Failure.class, () -> Patches.diff(before, after, List.of(name))).code);
        }
        for (byte[] content : List.of(new byte[]{0, 1}, new byte[]{(byte) 0xff}, "v=2\r\n".getBytes(UTF_8),
                "v=2".getBytes(UTF_8), "v=2\nextra\n".getBytes(UTF_8))) {
            Files.write(after.resolve("pom.xml"), content);
            assertEquals("UNSUPPORTED_DIFF", assertThrows(Failure.class,
                    () -> Patches.diff(before, after, List.of("pom.xml"))).code);
        }
    }

    private static void write(Path root, String name, String text) throws IOException {
        var file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
