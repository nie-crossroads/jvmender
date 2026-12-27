package dev.jvmender.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Only a bounded diagnostic tail is kept in memory. Never forward raw output to callers. */
public final class ChildProcess {
    private static final Set<String> ENVIRONMENT = Set.of("PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP",
            "TMPDIR", "PATHEXT", "HOME", "USERPROFILE", "LANG", "APPDATA", "LOCALAPPDATA");

    private ChildProcess() {}

    public record Output(int exit, String text) {}

    public static Output run(Path directory, List<String> command, Map<String, String> extra, Duration limit)
            throws IOException, Analysis.Failure {
        var builder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
        filterEnvironment(builder.environment());
        builder.environment().putAll(extra);
        var process = builder.start();
        var output = new ByteArrayOutputStream();
        try (var stream = process.getInputStream()) {
            process.getOutputStream().close();
            Thread reader = Thread.startVirtualThread(() -> {
                try {
                    byte[] buffer = new byte[8192];
                    for (int n; (n = stream.read(buffer)) != -1;) {
                        if (output.size() > 256 * 1024) output.reset();
                        output.write(buffer, 0, n);
                    }
                } catch (IOException ignored) {
                    // Closing a timed-out process also closes this pipe.
                }
            });
            if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new Analysis.Failure("PROCESS_TIMEOUT", ".", "子进程超时，已停止。", true);
            }
            reader.join(Duration.ofSeconds(2));
            return new Output(process.exitValue(), output.toString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Analysis.Failure("INTERRUPTED", ".", "分析被中断。");
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    static void filterEnvironment(Map<String, String> environment) {
        environment.keySet().removeIf(key -> !ENVIRONMENT.contains(key.toUpperCase(java.util.Locale.ROOT)));
    }
}
