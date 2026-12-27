package dev.jvmender.engine;

import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Execution;
import dev.jvmender.core.Plan;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static java.nio.charset.StandardCharsets.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Apply one sealed step in a disposable source copy. Validate every edit before writing any file. */
public final class MigrationEngine implements Execution.Rewriter {
    @Override
    public void rewrite(Path root, Plan.Step step) throws IOException, Failure {
        Map<String, List<Plan.Change>> groups = new LinkedHashMap<>();
        for (var change : step.changes()) {
            require(change.line() > 0 && change.locator() != null && change.before() != null && change.after() != null);
            groups.computeIfAbsent(change.file(), ignored -> new ArrayList<>()).add(change);
        }
        Map<Path, byte[]> updates = new LinkedHashMap<>();
        root = root.toAbsolutePath().normalize();
        for (var entry : groups.entrySet()) {
            String relative = entry.getKey();
            Path file = resolve(root, relative);
            var changes = entry.getValue();
            // Properties use ASCII keys. Preserve the rest of the file byte for byte, regardless of encoding.
            boolean properties = relative.matches("(.*/)?src/main/resources/application\\.properties");
            var charset = properties ? ISO_8859_1 : UTF_8;
            String source = Files.readString(file, charset);
            require(source.indexOf('\0') < 0);
            List<Edit> edits;
            if (file.getFileName().toString().equals("pom.xml")) {
                edits = PomEditor.edits(source, changes);
            } else if (relative.matches("(.*/)?src/(main|test)/java/.+\\.java")) {
                edits = ServletEditor.edits(file, source, changes);
            } else if (properties || file.getFileName().toString().equals("Dockerfile")) {
                require(changes.size() == 1);
                edits = ServiceConfig.edits(source, changes.getFirst(), properties);
            } else {
                throw unsafe();
            }
            String result = apply(source, edits);
            if (!source.equals(result)) require(updates.put(file, result.getBytes(charset)) == null);
        }
        for (var update : updates.entrySet()) {
            // Replace the directory entry so a pre-existing hard link cannot modify a sibling or a cache file.
            Path file = update.getKey();
            Path temp = Files.createTempFile(file.getParent(), ".jvmender-", ".tmp");
            try {
                Files.write(temp, update.getValue());
                Files.move(temp, file, REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    private static Path resolve(Path root, String relative) throws IOException, Failure {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS) || relative == null || relative.contains("\\")
                || relative.contains(":") || relative.chars().anyMatch(Character::isISOControl)) throw unsafe();
        Path file = root;
        for (String part : relative.split("/", -1)) {
            if (part.isBlank() || part.startsWith(".") || part.endsWith(".") || part.endsWith(" ")
                    || part.equalsIgnoreCase("target")) throw unsafe();
            file = file.resolve(part);
            if (Files.isSymbolicLink(file)) throw unsafe();
        }
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !file.toRealPath().startsWith(root.toRealPath())) throw unsafe();
        return file;
    }

    record Edit(int start, String actual, String replacement) {}

    private static String apply(String source, List<Edit> edits) throws Failure {
        require(!edits.isEmpty());
        StringBuilder result = new StringBuilder(source);
        int limit = source.length();
        for (var edit : edits.stream().sorted(Comparator.comparingInt(Edit::start).reversed()).toList()) {
            int end = edit.start() + edit.actual().length();
            require(end <= limit && source.startsWith(edit.actual(), edit.start()));
            result.replace(edit.start(), end, edit.replacement());
            limit = edit.start();
        }
        return result.toString();
    }

    static void require(boolean valid) throws Failure {
        if (!valid) throw new Failure("REWRITE_MISMATCH", ".", "无法唯一核对计划中的声明、位置或原值，请重新分析并规划。");
    }

    private static Failure unsafe() {
        return new Failure("UNSAFE_PATH", ".", "改写路径超出规则范围、指向链接或不是普通文件。");
    }
}
