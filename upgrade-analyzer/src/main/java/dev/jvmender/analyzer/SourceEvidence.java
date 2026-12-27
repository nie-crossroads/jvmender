package dev.jvmender.analyzer;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import dev.jvmender.core.Inventory.Declaration;

import javax.tools.Diagnostic;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Collect only source references needed by the migration rules, never raw source lines. */
final class SourceEvidence {
    private static final Pattern JAVA_IMAGE = Pattern.compile(
            "(?i)^FROM\\s+((?:eclipse-temurin|amazoncorretto|openjdk|azul/zulu-openjdk):[0-9][\\w.+_-]*)(?:\\s+AS\\s+\\S+)?$");
    private static final Pattern API = Pattern.compile(
            "javax\\.(servlet|sql)(?:\\.[a-z][\\w$]*)*\\.(?:[A-Z][\\w$]*|\\*)");
    private static final String HEADER = "server.max-http-header-size";
    private static final Pattern KEY = Pattern.compile(Pattern.quote(HEADER) + "(?:[\\s:=]|$)");
    private final Path source;
    private final Path directory;
    private final String model;

    SourceEvidence(Path source, String path, String model) {
        this.source = source.toAbsolutePath().normalize();
        this.directory = this.source.resolve(path).normalize();
        this.model = model;
    }

    List<Declaration> collect(List<Declaration> build) throws IOException {
        var all = new ArrayList<>(build);
        runtime(all);
        configuration(all);
        javaTypes(all);
        return all.stream().distinct().sorted(Comparator.comparing(Declaration::file)
                .thenComparingInt(Declaration::line).thenComparing(Declaration::kind)
                .thenComparing(Declaration::locator).thenComparing(Declaration::raw)).toList();
    }

    private String relative(Path file) {
        return source.relativize(file).toString().replace('\\', '/');
    }

    private boolean local(Path file) throws IOException {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && file.toRealPath().startsWith(source.toRealPath());
    }

    private void runtime(List<Declaration> all) throws IOException {
        Path docker = directory.resolve("Dockerfile");
        if (!local(docker)) return;
        Declaration runtime = null;
        int line = 0;
        for (String text : Files.readAllLines(docker)) {
            line++;
            if (!text.strip().matches("(?i)FROM\\s+.*")) continue;
            var image = JAVA_IMAGE.matcher(text.strip());
            runtime = image.matches()
                    ? new Declaration("runtime", relative(docker), model, "FROM", line, image.group(1))
                    : null;
        }
        if (runtime != null) all.add(runtime);
    }

    private void configuration(List<Declaration> all) throws IOException {
        Path file = directory.resolve("src/main/resources/application.properties");
        if (!local(file)) return;
        int line = 0;
        boolean continued = false;
        // The supported property is ASCII. Ignore values, comments and continuation lines.
        try (var reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            for (String text; (text = reader.readLine()) != null;) {
                line++;
                String key = text.stripLeading();
                if (!continued && (key.startsWith("#") || key.startsWith("!"))) continue;
                if (!continued && KEY.matcher(key).lookingAt()) {
                    all.add(new Declaration("configKey", relative(file), model, HEADER, line, HEADER));
                }
                int end = text.length();
                while (end > 0 && text.charAt(end - 1) == '\\') end--;
                continued = (text.length() - end) % 2 != 0;
            }
        }
    }

    private void javaTypes(List<Declaration> all) throws IOException {
        var files = new ArrayList<Path>();
        for (String tree : List.of("src/main/java", "src/test/java")) {
            Path root = directory.resolve(tree);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.toRealPath().startsWith(source.toRealPath())) {
                continue;
            }
            try (var paths = Files.walk(root)) {
                paths.filter(p -> p.toString().endsWith(".java") && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                        .forEach(files::add);
            }
        }
        if (files.isEmpty()) return;
        // Parse only. No project classpath, annotation processors, diagnostics or generated classes.
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var manager = compiler.getStandardFileManager(d -> {}, Locale.ROOT, StandardCharsets.UTF_8)) {
            Set<Path> unparsed = new HashSet<>(files);
            Map<Path, Integer> errors = new HashMap<>();
            var task = (JavacTask) compiler.getTask(null, manager, diagnostic -> {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getSource() != null) {
                    long line = diagnostic.getLineNumber();
                    errors.merge(Path.of(diagnostic.getSource().toUri()),
                            line > 0 && line <= Integer.MAX_VALUE ? (int) line : 1, Math::min);
                }
            }, List.of("-proc:none", "-Xmaxerrs", "0"), null, manager.getJavaFileObjectsFromPaths(files));
            var positions = Trees.instance(task).getSourcePositions();
            for (CompilationUnitTree unit : task.parse()) {
                Path file = Path.of(unit.getSourceFile().toUri());
                if (errors.containsKey(file)) continue;
                unparsed.remove(file);
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitMemberSelect(MemberSelectTree tree, Void unused) {
                        char first = tree.getIdentifier().charAt(0);
                        if ((first == '*' || Character.isUpperCase(first)) && tree.getExpression() instanceof MemberSelectTree) {
                            var api = API.matcher(tree.toString());
                            if (api.matches()) {
                                int line = Math.toIntExact(unit.getLineMap().getLineNumber(positions.getStartPosition(unit, tree)));
                                String kind = api.group(1).equals("servlet") ? "servletApi" : "sqlApi";
                                all.add(new Declaration(kind, relative(file), model, "type[" + api.group() + "]", line, api.group()));
                            }
                        }
                        return super.visitMemberSelect(tree, unused);
                    }
                }.scan(unit, null);
            }
            // Preserve an evidence gap even if javac produced no compilation unit for a file.
            for (Path file : unparsed) {
                all.add(new Declaration("javaParseError", relative(file), model, "compilationUnit",
                        errors.getOrDefault(file, 1), "unparsed"));
            }
        }
    }
}
