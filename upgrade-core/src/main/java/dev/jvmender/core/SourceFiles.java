package dev.jvmender.core;

import dev.jvmender.core.Analysis.Failure;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** A single copy and digest convention for analysis, baseline and each migration step. */
public final class SourceFiles {
    private SourceFiles() {}

    private static boolean excluded(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return Set.of(".git", ".local", "target", ".idea", ".vscode", "node_modules").contains(name)
                || name.startsWith(".env") || name.startsWith("application-local.")
                || name.matches(".*\\.(pem|key|p12|pfx|jks)");
    }

    public static void copySource(Path root, Path copy) throws IOException, Failure {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (!dir.equals(root) && excluded(dir)) return FileVisitResult.SKIP_SUBTREE;
                    if (attrs.isOther() || attrs.isSymbolicLink()) throw new FileSystemLoopException("link");
                    Files.createDirectory(copy.resolve(root.relativize(dir)));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!excluded(file)) {
                        if (!attrs.isRegularFile() || attrs.isSymbolicLink()) throw new FileSystemLoopException("link");
                        Files.copy(file, copy.resolve(root.relativize(file)), LinkOption.NOFOLLOW_LINKS);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (FileSystemLoopException e) {
            throw new Failure("UNSAFE_SOURCE", ".", "源码包含链接或特殊文件，已停止。");
        }
    }

    /** Length-prefixed UTF-8 paths and bytes, sorted using repository separators. */
    public static String digest(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            MessageDigest hash = sha256();
            var paths = files.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/')).sorted().toList();
            byte[] buffer = new byte[8192];
            for (String name : paths) {
                Path file = root.resolve(name);
                byte[] path = name.getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4).putInt(path.length).array());
                hash.update(path);
                hash.update(ByteBuffer.allocate(8).putLong(Files.size(file)).array());
                try (var input = Files.newInputStream(file)) {
                    for (int n; (n = input.read(buffer)) != -1;) hash.update(buffer, 0, n);
                }
            }
            return HexFormat.of().formatHex(hash.digest());
        }
    }

    public static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
