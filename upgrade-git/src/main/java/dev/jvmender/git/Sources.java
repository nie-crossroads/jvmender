package dev.jvmender.git;

import dev.jvmender.core.Analysis;
import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.ChildProcess;
import dev.jvmender.core.Inventory.SourceSnapshot;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/** A caller grants access to an exact repository independently of the requested ref. */
public final class Sources implements Analysis.SourceReader {
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");
    private final Set<String> authorized;
    private final Git git;

    @FunctionalInterface
    interface Git {
        String run(Path directory, String... arguments) throws Failure;
    }

    public Sources(Set<String> authorized) {
        this(authorized, Sources::runGit);
    }

    Sources(Set<String> authorized, Git git) {
        this.authorized = Set.copyOf(authorized);
        this.git = git;
    }

    @Override
    public SourceSnapshot prepare(Analysis.Request request, Path workspace) throws IOException, Failure {
        String repo = request.repository();
        String ref = request.ref();
        String commit = null;
        String identity = "local";
        Path root;
        if (repo.matches("^[A-Za-z][A-Za-z0-9+.-]+:.*") || repo.startsWith("git@")
                || repo.startsWith("\\\\") || repo.startsWith("//")) {
            if (!authorized.contains(repo)) {
                throw new Failure("REPOSITORY_DENIED", ".", "仓库未获授权，未拉取或构建。");
            }
            URI uri;
            try {
                uri = URI.create(repo);
            } catch (IllegalArgumentException e) {
                throw new Failure("INVALID_REPOSITORY", ".", "Git URI 格式无效。");
            }
            if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || uri.getPath() == null || uri.getPath().isBlank()
                    || uri.getPath().startsWith("//") || uri.getPath().contains("\\")
                    || !(("https".equals(uri.getScheme()) && uri.getHost() != null)
                    || ("file".equals(uri.getScheme()) && uri.getAuthority() == null))) {
                throw new Failure("INVALID_REPOSITORY", ".", "请提供不含凭据的 HTTPS 或本机 file URI。");
            }
            identity = "file".equals(uri.getScheme()) ? localIdentity(Path.of(uri).toRealPath()) : repo;
            if (ref == null) ref = "HEAD";
            validateRef(ref);
            root = checkout(workspace, repo, ref);
            commit = git.run(root, "rev-parse", "HEAD");
        } else {
            Path local = Path.of(repo).toRealPath();
            if (!Files.isDirectory(local) || workspace.startsWith(local)) {
                throw new Failure("INVALID_SOURCE", ".", "请选择源码目录，临时工作区须位于源码树外。");
            }
            if (Files.exists(local.resolve(".git"))) {
                identity = localIdentity(local);
                if (ref == null) {
                    if (!git.run(local, "status", "--porcelain", "--untracked-files=normal").isBlank()) {
                        throw new Failure("DIRTY_WORKTREE", ".", "工作区有未提交改动，请明确选择 --ref 或使用干净副本。");
                    }
                    ref = "HEAD";
                }
                validateRef(ref);
                commit = git.run(local, "rev-parse", "--verify", ref + "^{commit}");
                if (!SHA.matcher(commit).matches()) throw gitFailure();
                root = checkout(workspace, local.toUri().toASCIIString(), commit);
            } else {
                if (ref != null) throw new Failure("INVALID_REF", ".", "普通目录不能指定 Git ref。");
                root = local;
            }
        }
        if (commit != null && !SHA.matcher(commit).matches()) throw gitFailure();
        Path copy = workspace.resolve("source");
        copySource(root, copy);
        if (!Files.isRegularFile(copy.resolve("pom.xml"))) {
            throw new Failure("POM_MISSING", ".", "源码根目录缺少 pom.xml。");
        }
        return new SourceSnapshot(identity, ref, commit, digest(copy), ".", List.copyOf(request.profiles()));
    }

    private static void validateRef(String ref) throws Failure {
        if (!ref.matches("[a-zA-Z0-9_][a-zA-Z0-9_./-]*") || ref.contains("..") || ref.endsWith("/")) {
            throw new Failure("INVALID_REF", ".", "仅支持分支名或完整提交 SHA。");
        }
    }

    private static String localIdentity(Path root) {
        byte[] bytes = root.toUri().toASCIIString().getBytes(StandardCharsets.UTF_8);
        return "file:sha256:" + HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private Path checkout(Path workspace, String repo, String ref) throws IOException, Failure {
        Path checkout = Files.createDirectory(workspace.resolve("checkout"));
        git.run(checkout, "init", "--quiet", "--template=");
        String wanted = ref.equals("HEAD") || SHA.matcher(ref).matches() ? ref : "refs/heads/" + ref;
        git.run(checkout, "fetch", "--quiet", "--no-tags", "--depth=1", "--no-recurse-submodules", repo, wanted);
        String fixed = git.run(checkout, "rev-parse", "--verify", "FETCH_HEAD^{commit}");
        if (!SHA.matcher(fixed).matches() || (SHA.matcher(ref).matches() && !fixed.equals(ref))) throw gitFailure();
        git.run(checkout, "checkout", "--quiet", "--detach", fixed);
        if (Files.exists(checkout.resolve(".gitmodules"))) {
            throw new Failure("SUBMODULE_UNSUPPORTED", ".", "子模块尚需单独授权，未执行构建。");
        }
        return checkout;
    }

    private static String runGit(Path dir, String... args) throws Failure {
        var command = new ArrayList<>(List.of("git", "--no-optional-locks", "-c", "core.hooksPath=/dev/null",
                "-c", "core.fsmonitor=false", "-c", "core.autocrlf=false", "-c", "http.followRedirects=false"));
        command.addAll(List.of(args));
        try {
            var output = ChildProcess.run(dir, command, Map.of("GIT_CONFIG_NOSYSTEM", "1",
                    "GIT_CONFIG_GLOBAL", System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null",
                    "GIT_TERMINAL_PROMPT", "0", "GIT_ALLOW_PROTOCOL", "https:file"), Duration.ofMinutes(2));
            if (output.exit() != 0) throw gitFailure();
            return output.text().strip();
        } catch (IOException e) {
            throw new Failure("GIT_MISSING", ".", "无法启动 Git，请检查 PATH。");
        }
    }

    private static Failure gitFailure() {
        return new Failure("GIT_FAILED", ".", "Git 无法读取仓库或定位提交，请核对权限、分支和提交。");
    }

    private static boolean excluded(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return Set.of(".git", ".local", "target", ".idea", ".vscode", "node_modules").contains(name)
                || name.startsWith(".env") || name.startsWith("application-local.")
                || name.matches(".*\\.(pem|key|p12|pfx|jks)");
    }

    private static void copySource(Path root, Path copy) throws IOException, Failure {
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

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
