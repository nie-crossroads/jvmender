package dev.jvmender.core;

import java.io.IOException;
import java.nio.file.*;
import java.util.Comparator;

/** Only owns a directory it created. Never follow links during cleanup. */
public final class Workspace implements AutoCloseable {
    private final Path path;

    public Workspace() throws IOException {
        path = Files.createTempDirectory("jvmender-");
    }

    public Path path() {
        return path;
    }

    @Override
    public void close() throws IOException {
        try (var files = Files.walk(path)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(file);
                } catch (AccessDeniedException e) {
                    // Git for Windows marks fetched packfiles read-only.
                    if (!file.startsWith(path.resolve("checkout/.git/objects"))
                            || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw e;
                    Files.setAttribute(file, "dos:readonly", false, LinkOption.NOFOLLOW_LINKS);
                    Files.delete(file);
                }
            }
        }
    }
}
