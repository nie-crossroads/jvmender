package dev.jvmender.analyzer;

import dev.jvmender.core.Analysis;
import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.ChildProcess;

import java.io.File;
import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

public final class MavenAnalyzer implements Analysis.Analyzer {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final String PROBE = "dev/jvmender/probe/InventoryProbe.class";
    private static final Pattern MISSING = Pattern.compile(
            "The POM for ([A-Za-z0-9_.:+-]+) is missing|(?:Non-resolvable (?:parent POM|import POM).*?)([\\w.-]+:[\\w.-]+:pom:[\\w.-]+)");
    private static final Pattern MODULE = Pattern.compile("(?:on project |The project [^: ]+:)([\\w.-]+)");

    @Override
    public Analysis.Result analyze(Analysis.Request request, Path workspace) throws IOException, Failure {
        Path source = workspace.resolve("source");
        Path home = request.javaHome().toAbsolutePath().normalize();
        Path java = home.resolve(WINDOWS ? "bin/java.exe" : "bin/java");
        if (!Files.isRegularFile(java) || !Files.isRegularFile(home.resolve(WINDOWS ? "bin/javac.exe" : "bin/javac"))) {
            throw new Failure("JDK_MISSING", ".", "所选构建 JDK 缺少 java 或 javac，请检查 --java-home。");
        }
        for (String profile : request.profiles()) {
            if (!profile.matches("[a-zA-Z0-9_][a-zA-Z0-9._-]*")) {
                throw new Failure("INVALID_PROFILE", ".", "请传入要启用的 Maven profile ID。");
            }
        }
        Path maven = mavenHome();
        Path report = workspace.resolve("inventory.xml");
        // Direct classworlds invocation keeps arguments out of cmd.exe and preserves Maven settings.
        var command = new ArrayList<>(List.of(java.toString(), "-Dfile.encoding=UTF-8",
                "-Dmaven.home=" + maven, "-Dclassworlds.conf=" + maven.resolve("bin/m2.conf"),
                "-Dmaven.multiModuleProjectDirectory=" + source,
                "-Dmaven.ext.class.path=" + probe(), "-Djvmender.report=" + report,
                "-cp", maven.resolve("boot") + File.separator + "*",
                "org.codehaus.plexus.classworlds.launcher.Launcher", "-B", "-ntp"));
        if (request.offline()) command.add("-o");
        if (!request.profiles().isEmpty()) command.add("-P" + String.join(",", request.profiles()));
        command.add("validate");
        var output = ChildProcess.run(source, command, Map.of("JAVA_HOME", home.toString(),
                "PATH", home.resolve("bin") + File.pathSeparator + System.getenv("PATH")), Duration.ofMinutes(3));
        var missing = MISSING.matcher(output.text());
        if (Files.isRegularFile(report)) {
            var result = new ReportReader(source).read(report, request);
            if (output.exit() == 0 && !missing.find()) return result;
            missing.reset();
        }
        var module = MODULE.matcher(output.text());
        String name = module.find() ? module.group(1) : ".";
        if (missing.find()) {
            throw new Failure("DEPENDENCY_MISSING", name, "无法解析 POM " +
                    (missing.group(1) == null ? missing.group(2) : missing.group(1)));
        }
        throw new Failure("MAVEN_FAILED", name, "Maven 无法读取生效模型或执行 validate，请核对 POM、插件和工具链。");
    }

    private static Path probe() throws IOException {
        var resource = MavenAnalyzer.class.getClassLoader().getResource(PROBE);
        if (resource == null) throw new IOException("Missing probe");
        try {
            if (resource.openConnection() instanceof JarURLConnection jar) {
                return Path.of(jar.getJarFileURL().toURI());
            }
            Path path = Path.of(resource.toURI());
            for (int i = 0; i < PROBE.split("/").length; i++) path = path.getParent();
            return path;
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }

    private static Path mavenHome() throws Failure {
        List<String> candidates = new ArrayList<>();
        candidates.add(System.getProperty("maven.home"));
        candidates.add(System.getenv("MAVEN_HOME"));
        candidates.add(System.getenv("M2_HOME"));
        for (String dir : System.getenv("PATH").split(Pattern.quote(File.pathSeparator))) {
            try {
                Path executable = Path.of(dir, WINDOWS ? "mvn.cmd" : "mvn");
                if (Files.isRegularFile(executable)) candidates.add(executable.toRealPath().getParent().getParent().toString());
            } catch (IOException | IllegalArgumentException ignored) {
                // Continue with the next PATH entry.
            }
        }
        for (String candidate : candidates) {
            if (candidate != null && Files.isRegularFile(Path.of(candidate, "bin", "m2.conf"))) {
                return Path.of(candidate).toAbsolutePath();
            }
        }
        throw new Failure("MAVEN_MISSING", ".", "未找到 Maven 3.9.x，请检查 MAVEN_HOME 或 PATH。");
    }
}
