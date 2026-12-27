package dev.jvmender.engine;

import com.sun.source.tree.ImportTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Plan.Change;

import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.tools.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static dev.jvmender.engine.MigrationEngine.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Change the package prefix only on qualified Servlet types or wildcard imports identified by the plan. */
final class ServletEditor {
    private ServletEditor() {}

    private record Reference(int line, String name) {}

    static List<Edit> edits(Path file, String source, List<Change> changes) throws IOException, Failure {
        Map<Reference, Change> requested = new HashMap<>();
        for (var change : changes) {
            require(change.kind().equals("servletApi") && change.locator().equals("type[" + change.before() + "]")
                    && change.before().matches("javax\\.servlet(?:\\.[a-z][\\w$]*)*\\.(?:[A-Z][\\w$]*|\\*)")
                    && change.after().equals("jakarta" + change.before().substring("javax".length())));
            require(requested.put(new Reference(change.line(), change.before()), change) == null);
            requested.put(new Reference(change.line(), change.after()), change);
        }

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var input = new SimpleJavaFileObject(file.toUri(), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignored) { return source; }
        };
        var edits = new ArrayList<Edit>();
        Set<Change> matched = new HashSet<>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, UTF_8)) {
            // Do not load project code. javac still distinguishes package/type symbols from local variables.
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, List.of());
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null, List.of(input));
            var unit = task.parse().iterator().next();
            require(diagnostics.getDiagnostics().stream().noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR));
            var trees = Trees.instance(task);
            task.analyze();
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMemberSelect(MemberSelectTree tree, Void unused) {
                    long start = trees.getSourcePositions().getStartPosition(unit, tree);
                    if (start >= 0) {
                        int line = Math.toIntExact(unit.getLineMap().getLineNumber(start));
                        var change = requested.get(new Reference(line, tree.toString()));
                        if (change != null && servletType(tree)) {
                            String prefix = tree.toString().equals(change.before()) ? "javax" : "jakarta";
                            edits.add(new Edit(Math.toIntExact(start), prefix, "jakarta"));
                            matched.add(change);
                        }
                    }
                    return super.visitMemberSelect(tree, unused);
                }

                private boolean servletType(MemberSelectTree tree) {
                    var path = getCurrentPath();
                    if (!(trees.getElement(new TreePath(path, tree.getExpression())) instanceof PackageElement pkg)
                            || !pkg.getQualifiedName().contentEquals(tree.getExpression().toString())) return false;
                    if (tree.getIdentifier().contentEquals("*")) return path.getParentPath().getLeaf() instanceof ImportTree;
                    return trees.getElement(path) instanceof TypeElement type
                            && type.getQualifiedName().contentEquals(tree.toString());
                }
            }.scan(unit, null);
        }
        require(matched.containsAll(changes));
        return edits;
    }
}
