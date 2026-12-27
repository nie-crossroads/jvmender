package dev.jvmender.core;

import dev.jvmender.core.Inventory.*;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Adapters receive a private, short-lived directory. Authorization belongs to the source adapter. */
public final class Analysis {
    public record Request(String repository, String ref, List<String> profiles, Path javaHome, boolean offline) {}
    public record Result(BuildContext build, List<Inventory.Module> modules, List<Component> components) {}

    @FunctionalInterface
    public interface SourceReader {
        SourceSnapshot prepare(Request request, Path workspace) throws IOException, Failure;
    }

    @FunctionalInterface
    public interface Analyzer {
        Result analyze(Request request, Path workspace) throws IOException, Failure;
    }

    public static final class Failure extends Exception {
        public final String code;
        public final String module;
        public final boolean retryable;

        public Failure(String code, String module, String message) {
            this(code, module, message, false);
        }

        public Failure(String code, String module, String message, boolean retryable) {
            super(message);
            this.code = code;
            this.module = module;
            this.retryable = retryable;
        }
    }

    private final SourceReader sources;
    private final Analyzer analyzer;

    public Analysis(SourceReader sources, Analyzer analyzer) {
        this.sources = sources;
        this.analyzer = analyzer;
    }

    public Inventory run(Request request) {
        var checks = new ArrayList<Check>();
        SourceSnapshot source = null;
        String stage = "source";
        long start = System.nanoTime();
        try {
            Path workspace = Files.createTempDirectory("jvmender-");
            try {
                source = sources.prepare(request, workspace);
                checks.add(check(stage, "passed", start));
                stage = "analyze";
                start = System.nanoTime();
                var result = analyzer.analyze(request, workspace);
                checks.add(check(stage, "passed", start));
                return new Inventory(1, "analyzed", true, source, result.build(),
                        result.modules(), result.components(), List.copyOf(checks), null, null);
            } finally {
                // Walk without following links, including links created by a build.
                try (var files = Files.walk(workspace)) {
                    for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        try {
                            Files.deleteIfExists(file);
                        } catch (AccessDeniedException e) {
                            // Git for Windows marks fetched packfiles read-only.
                            if (!file.startsWith(workspace.resolve("checkout/.git/objects"))
                                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw e;
                            Files.setAttribute(file, "dos:readonly", false, LinkOption.NOFOLLOW_LINKS);
                            Files.delete(file);
                        }
                    }
                }
            }
        } catch (Failure e) {
            checks.add(check(stage, "failed", start));
            return Inventory.failed(source, checks, new Problem(e.code, stage, e.retryable, e.module, e.getMessage()));
        } catch (IOException | RuntimeException e) {
            checks.add(check(stage, "failed", start));
            return Inventory.failed(source, checks, new Problem("WORKSPACE_ERROR", stage, false, ".",
                    "无法读取、处理或清理临时副本，请检查项目结构与文件权限。"));
        }
    }

    private static Check check(String stage, String status, long start) {
        return new Check(stage, status, (System.nanoTime() - start) / 1_000_000);
    }
}
