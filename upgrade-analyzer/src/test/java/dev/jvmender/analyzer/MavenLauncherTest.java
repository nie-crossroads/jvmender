package dev.jvmender.analyzer;

import dev.jvmender.core.Analysis;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MavenLauncherTest {
    @Test
    void readsLegacyAndCurrentToolchainVersions(@TempDir Path home) throws Exception {
        assertNull(MavenLauncher.majorVersion(home));
        Files.writeString(home.resolve("release"), "JAVA_VERSION=\"1.8.0_221\"\n");
        assertEquals("8", MavenLauncher.majorVersion(home));
        Files.writeString(home.resolve("release"), "JAVA_VERSION=\"17.0.21.1\"\n");
        assertEquals("17", MavenLauncher.majorVersion(home));
        Files.writeString(home.resolve("release"), "JAVA_VERSION=\"25\"\n");
        assertEquals("25", MavenLauncher.majorVersion(home));
    }

    @Test
    void rejectsMalformedProfilesAndDiscardsAPreviousInventory(@TempDir Path workspace) throws Exception {
        Path old = Files.writeString(workspace.resolve("inventory.xml"), "<inventory/>");
        var request = new Analysis.Request(".", null, List.of("prod,-Pother"), Path.of(System.getProperty("java.home")), true);
        var error = assertThrows(Analysis.Failure.class, () -> new MavenAnalyzer(Duration.ofSeconds(1)).analyze(request, workspace));
        assertEquals("INVALID_PROFILE", error.code);
        assertFalse(Files.exists(old));
    }
}
