package dev.jvmender.engine;

import dev.jvmender.core.Analysis.Failure;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** P3 rules only replace text within lines. Emit a replayable unified diff with one context line on each side. */
final class Patches {
    private static final Pattern SEGMENT = Pattern.compile("[\\p{L}\\p{N}_$+-][\\p{L}\\p{N}_$.+-]*");
    private static final Pattern RESERVED = Pattern.compile("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?|target");
    private static final Pattern BINARY = Pattern.compile("[\\p{Cntrl}&&[^\\n\\r\\t]]|\\r(?!\\n)");
    // Redacting a hunk would silently change the patch or invalidate its context. Reject it instead.
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)fake[_-]?marker|secret|password|passwd|token|api[._ -]?key|authorization|private[._ -]?key"
            + "|credentials?|://[^\\s/\"'<>]+@|\\b(?:bearer|basic)\\s+\\S+"
            + "|\\b(?:gh[pousr]_|github_pat_|sk-|AKIA)[a-z0-9_-]{12,}");

    private Patches() {}

    static byte[] diff(Path before, Path after, List<String> files) throws IOException, Failure {
        var patch = new StringBuilder();
        for (String name : new TreeSet<>(files)) {
            String[] left = read(before, name);
            String[] right = read(after, name);
            if (left.length != right.length) throw unsupported();

            var changes = new BitSet();
            for (int i = 0; i < left.length; i++) {
                if (!left[i].equals(right[i])) {
                    if (ending(left[i]) != ending(right[i])) throw unsupported();
                    changes.set(i);
                }
            }
            if (changes.isEmpty()) continue;
            patch.append("diff --git a/").append(name).append(" b/").append(name)
                    .append("\n--- a/").append(name).append("\n+++ b/").append(name).append('\n');
            hunks(patch, changes, left, right);
        }
        if (SENSITIVE.matcher(patch).find()) {
            throw new Failure("SENSITIVE_PATCH", ".", "差异或上下文包含疑似凭据或敏感标记，未导出补丁。");
        }
        return patch.toString().getBytes(UTF_8);
    }

    private static void hunks(StringBuilder patch, BitSet changes, String[] left, String[] right) {
        int first = changes.nextSetBit(0);
        while (first >= 0) {
            int start = Math.max(0, first - 1);
            int end = first + 2;
            int next = changes.nextSetBit(first + 1);
            while (next >= 0 && next - 1 <= end) {
                end = next + 2;
                next = changes.nextSetBit(next + 1);
            }
            end = Math.min(left.length, end);
            String range = (start + 1) + "," + (end - start);
            patch.append("@@ -").append(range).append(" +").append(range).append(" @@\n");
            for (int i = start; i < end;) {
                if (changes.get(i)) {
                    int stop = changes.nextClearBit(i);
                    for (int j = i; j < stop; j++) line(patch, '-', left[j]);
                    while (i < stop) line(patch, '+', right[i++]);
                } else {
                    line(patch, ' ', left[i++]);
                }
            }
            first = next;
        }
    }

    private static int ending(String text) {
        return text.endsWith("\r\n") ? 2 : text.endsWith("\n") ? 1 : 0;
    }

    private static void line(StringBuilder patch, char prefix, String text) {
        patch.append(prefix).append(text);
        if (!text.endsWith("\n")) patch.append("\n\\ No newline at end of file\n");
    }

    private static String[] read(Path root, String name) throws IOException, Failure {
        Path file = root;
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw unsafe();
        for (String part : name.split("/", -1)) {
            if (!SEGMENT.matcher(part).matches() || part.endsWith(".") || RESERVED.matcher(part).matches()) throw unsafe();
            file = file.resolve(part);
            if (Files.isSymbolicLink(file)) throw unsafe();
        }
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !file.toRealPath().startsWith(root.toRealPath())) throw unsafe();
        try {
            String source = Files.readString(file, UTF_8);
            if (BINARY.matcher(source).find()) throw unsupported();
            return source.split("(?<=\n)");
        } catch (CharacterCodingException e) {
            throw unsupported();
        }
    }

    private static Failure unsafe() {
        return new Failure("UNSAFE_PATH", ".", "补丁路径不安全或文件缺失，已停止导出。");
    }

    private static Failure unsupported() {
        return new Failure("UNSUPPORTED_DIFF", ".", "仅支持保留原换行方式的 UTF-8 文本行内替换。");
    }
}
