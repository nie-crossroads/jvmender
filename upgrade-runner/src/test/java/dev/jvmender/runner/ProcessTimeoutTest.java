package dev.jvmender.runner;

import dev.jvmender.core.Analysis;
import dev.jvmender.core.ChildProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProcessTimeoutTest {
    @Test
    void timeoutStopsTheParentAndItsForkBeforeReturning(@TempDir Path root) throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        String classes = Path.of(Sleeper.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        var failure = assertThrows(Analysis.Failure.class, () -> ChildProcess.run(root,
                List.of(java, "-cp", classes, Sleeper.class.getName(), java, classes), Map.of(), Duration.ofSeconds(3)));
        assertEquals("PROCESS_TIMEOUT", failure.code);
        for (String file : List.of("parent.pid", "child.pid")) {
            long pid = Long.parseLong(Files.readString(root.resolve(file)));
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    public static class Sleeper {
        public static void main(String[] args) throws Exception {
            boolean parent = args.length > 0;
            Files.writeString(Path.of(parent ? "parent.pid" : "child.pid"), Long.toString(ProcessHandle.current().pid()));
            if (parent) {
                new ProcessBuilder(args[0], "-cp", args[1], Sleeper.class.getName()).inheritIO().start().waitFor();
            } else {
                Thread.sleep(Duration.ofSeconds(20));
            }
        }
    }
}
