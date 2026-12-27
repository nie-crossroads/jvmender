package dev.jvmender.analyzer;

import dev.jvmender.core.Analysis;
import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.ChildProcess;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Run both phases with the same JDK, profiles, settings and repository. Never invoke a shell. */
public final class MavenLauncher {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private final Path source;
    private final Path home;
    private final Path java;
    private final Path maven;
    private final String toolchainVersion;
    private final List<String> options = new ArrayList<>(List.of("-B", "-ntp"));

    public MavenLauncher(Path source, Analysis.Request request) throws Failure {
        this.source = source.toAbsolutePath().normalize();
        home = request.javaHome().toAbsolutePath().normalize();
        java = home.resolve(WINDOWS ? "bin/java.exe" : "bin/java");
        if (!Files.isRegularFile(java) || !Files.isRegularFile(home.resolve(WINDOWS ? "bin/javac.exe" : "bin/javac"))) {
            throw new Failure("JDK_MISSING", ".", "所选构建 JDK 缺少 java 或 javac，请检查 --java-home。");
        }
        for (String profile : request.profiles()) {
            if (!profile.matches("[a-zA-Z0-9_][a-zA-Z0-9._-]*")) {
                throw new Failure("INVALID_PROFILE", ".", "请传入要启用的 Maven profile ID。");
            }
        }
        if (request.offline()) options.add("-o");
        if (!request.profiles().isEmpty()) options.add("-P" + String.join(",", request.profiles()));
        maven = mavenHome();
        toolchainVersion = Files.notExists(Path.of(System.getProperty("user.home"), ".m2", "toolchains.xml"))
                ? majorVersion(home) : null;
    }

    ChildProcess.Output analyze(Path probe, Path report, Duration timeout) throws IOException, Failure {
        return run("validate", List.of("-Dmaven.ext.class.path=" + probe,
                "-Djvmender.report=" + report.toAbsolutePath()), List.of(), timeout);
    }

    public String verifyCommand() {
        String toolchain = toolchainVersion == null ? "" : " -t <toolchains-" + toolchainVersion + ".xml>";
        return "mvn " + String.join(" ", options) + toolchain + " verify";
    }

    public ChildProcess.Output verify(Duration timeout) throws IOException, Failure {
        if (toolchainVersion == null) return run("verify", List.of(), List.of(), timeout);
        // Surefire's jdkToolchain selector needs a matching entry even when Maven uses that same JDK.
        // A temporary user file still lets Maven merge its global toolchains and leaves ~/.m2 untouched.
        Path toolchains = Files.createTempFile("jvmender-toolchains-", ".xml");
        try {
            String directory = home.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            Files.writeString(toolchains, """
                    <toolchains>
                      <toolchain>
                        <type>jdk</type>
                        <provides><version>%s</version></provides>
                        <configuration><jdkHome>%s</jdkHome></configuration>
                      </toolchain>
                    </toolchains>
                    """.formatted(toolchainVersion, directory));
            return run("verify", List.of(), List.of("-t", toolchains.toString()), timeout);
        } finally {
            Files.deleteIfExists(toolchains);
        }
    }

    static String majorVersion(Path home) {
        try (var lines = Files.lines(home.resolve("release"))) {
            var version = Pattern.compile("^JAVA_VERSION=\"?(?:1\\.)?([0-9]+)\\b.*");
            return lines.map(version::matcher).filter(m -> m.matches()).map(m -> m.group(1)).findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private ChildProcess.Output run(String goal, List<String> properties, List<String> arguments, Duration timeout)
            throws IOException, Failure {
        var command = new ArrayList<>(List.of(java.toString(), "-Dfile.encoding=UTF-8",
                "-Dmaven.home=" + maven, "-Dclassworlds.conf=" + maven.resolve("bin/m2.conf"),
                "-Dmaven.multiModuleProjectDirectory=" + source));
        command.addAll(properties);
        command.addAll(List.of("-cp", maven.resolve("boot") + File.separator + "*",
                "org.codehaus.plexus.classworlds.launcher.Launcher"));
        command.addAll(options);
        command.addAll(arguments);
        command.add(goal);
        return ChildProcess.run(source, command, Map.of("JAVA_HOME", home.toString(),
                "PATH", home.resolve("bin") + File.pathSeparator + System.getenv("PATH")), timeout);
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
