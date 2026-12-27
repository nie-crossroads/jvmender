package dev.jvmender.analyzer;

import dev.jvmender.core.Analysis;
import dev.jvmender.core.Analysis.Failure;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;

public final class MavenAnalyzer implements Analysis.Analyzer {
    private static final String PROBE = "dev/jvmender/probe/InventoryProbe.class";
    private static final Pattern MISSING = Pattern.compile(
            "The POM for ([A-Za-z0-9_.:+-]+) is missing|(?:Non-resolvable (?:parent POM|import POM).*?)([\\w.-]+:[\\w.-]+:pom:[\\w.-]+)");
    private static final Pattern MODULE = Pattern.compile("(?:on project |The project [^: ]+:)([\\w.-]+)");
    private final Duration timeout;

    public MavenAnalyzer() {
        this(Duration.ofMinutes(3));
    }

    public MavenAnalyzer(Duration timeout) {
        this.timeout = timeout;
    }

    @Override
    public Analysis.Result analyze(Analysis.Request request, Path workspace) throws IOException, Failure {
        Path source = workspace.resolve("source");
        Path report = workspace.resolve("inventory.xml");
        Files.deleteIfExists(report);
        var output = new MavenLauncher(source, request).analyze(probe(), report, timeout);
        var missing = MISSING.matcher(output.text());
        if (Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) {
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
}
