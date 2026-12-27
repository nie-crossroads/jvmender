package dev.jvmender.cli;

import dev.jvmender.analyzer.MavenAnalyzer;
import dev.jvmender.core.Analysis;
import dev.jvmender.core.Inventory;
import dev.jvmender.git.Sources;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

@Command(name = "jvmender", description = "分析可信 Maven 项目，规划升级并在独立副本验证补丁。")
public final class Jvmender {
    private static final JsonMapper JSON = JsonMapper.builder().enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).build();

    @Command(name = "analyze", description = "标准输出为 UTF-8 JSON，摘要和诊断写入标准错误。")
    static final class Analyze {
        @Option(names = "--repo", required = true, description = "本地目录或已授权的 HTTPS、file 仓库 URI")
        String repository;
        @Option(names = "--ref", description = "分支名或完整提交 SHA，默认 HEAD")
        String ref;
        @Option(names = "--allow-repo", description = "明确授权的完整 Git URI，可重复")
        Set<String> authorized = new HashSet<>();
        @Option(names = "--profile", split = ",", description = "启用的 profile，可重复或用逗号分隔")
        List<String> profiles = new ArrayList<>();
        @Option(names = "--java-home", description = "目标 Maven 使用的 JDK，默认使用 CLI 的 JDK")
        Path javaHome = Path.of(System.getProperty("java.home"));
        @Option(names = "--offline", description = "让 Maven 仅使用已有缓存")
        boolean offline;
    }

    @Option(names = {"-h", "--help"}, usageHelp = true, scope = CommandLine.ScopeType.INHERIT)
    boolean help;

    public static void main(String[] args) {
        System.exit(run(args, new PrintStream(System.out, true, StandardCharsets.UTF_8),
                new PrintStream(System.err, true, StandardCharsets.UTF_8)));
    }

    static int run(String[] args, PrintStream stdout, PrintStream stderr) {
        var options = new Analyze();
        var plan = new PlanCommand();
        var apply = new ApplyCommand();
        var cli = new CommandLine(new Jvmender()).addSubcommand(options).addSubcommand(plan)
                .addSubcommand(apply).setExpandAtFiles(false);
        Inventory inventory;
        try {
            var parsed = cli.parseArgs(args);
            if (parsed.isUsageHelpRequested() || parsed.hasSubcommand() && parsed.subcommand().isUsageHelpRequested()) {
                (parsed.hasSubcommand() ? parsed.subcommand() : parsed).commandSpec().commandLine().usage(stdout);
                return 0;
            }
            if (parsed.hasSubcommand() && parsed.subcommand().commandSpec().userObject() == plan) {
                return plan.run(stdout, stderr);
            }
            if (parsed.hasSubcommand() && parsed.subcommand().commandSpec().userObject() == apply) {
                return apply.run(stdout, stderr);
            }
            if (!parsed.hasSubcommand() || options.repository.isBlank()) throw new IllegalArgumentException();
            var request = new Analysis.Request(options.repository, options.ref,
                    options.profiles.stream().distinct().sorted().toList(), options.javaHome, options.offline);
            inventory = new Analysis(new Sources(options.authorized), new MavenAnalyzer()).run(request);
        } catch (CommandLine.ParameterException | IllegalArgumentException e) {
            if (args.length > 0 && args[0].equals("plan")) return PlanCommand.invalid(stdout, stderr);
            if (args.length > 0 && args[0].equals("apply")) return ApplyCommand.invalid(stdout, stderr);
            inventory = Inventory.failed(null, List.of(), new Inventory.Problem("INVALID_REQUEST", "input", false,
                    ".", "请检查参数，使用 jvmender analyze --help 查看用法。"));
        }
        stdout.println(JSON.writeValueAsString(inventory));
        var error = inventory.error();
        if (error != null) {
            stderr.printf("[%s] %s · %s%n", error.code(), error.module(), error.message());
            if (error.code().startsWith("INVALID_")) return 2;
            return error.retryable() ? 4 : 5;
        }
        stderr.printf("分析完成，共 %d 个模块，%d 条依赖。Maven %s，JDK %s。%n",
                inventory.modules().size(), inventory.resolvedVersions().size(),
                inventory.build().mavenVersion(), inventory.build().mavenJdk());
        for (var module : inventory.modules()) {
            stderr.printf("  %s · %s · 编译目标 %s · 测试 JDK %s · 运行时 %s%n",
                    module.path(), module.coordinates(), module.compileTarget(), module.testJdk(), module.runtime());
        }
        return 0;
    }
}
