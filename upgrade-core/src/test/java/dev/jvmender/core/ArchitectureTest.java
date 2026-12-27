package dev.jvmender.core;

import org.junit.jupiter.api.Test;

import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.Utf8Entry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ArchitectureTest {
    @Test
    void coreDoesNotLinkToAdaptersPersistenceHttpOrRewriters() throws Exception {
        var forbidden = List.of("java/sql/", "javax/sql/", "java/net/http/", "org/apache/http/",
                "org/apache/hc/", "okhttp3/", "org/springframework/", "org/mybatis/", "org/apache/ibatis/",
                "org/postgresql/", "org/openrewrite/", "org/apache/maven/", "dev/jvmender/analyzer/",
                "dev/jvmender/git/", "dev/jvmender/cli/", "dev/jvmender/server/", "dev/jvmender/planner/",
                "tools/jackson/");
        try (var files = Files.walk(Path.of("target/classes"))) {
            var classes = files.filter(f -> f.toString().endsWith(".class")).toList();
            assertFalse(classes.isEmpty());
            for (var file : classes) {
                for (var entry : ClassFile.of().parse(file).constantPool()) {
                    if (entry instanceof Utf8Entry text) {
                        assertTrue(forbidden.stream().noneMatch(text.stringValue()::contains), file.toString());
                    }
                }
            }
        }
    }

    @Test
    void childEnvironmentExcludesPlatformSecretsAndJvmOverrides() {
        var env = new HashMap<>(Map.of("Path", "bin", "TEMP", "tmp",
                "JVMENDER_AI_API_KEY", "FAKE_MARKER", "SPRING_DATASOURCE_PASSWORD", "FAKE_MARKER",
                "GITHUB_TOKEN", "FAKE_MARKER", "JAVA_TOOL_OPTIONS", "FAKE_MARKER",
                "MAVEN_OPTS", "FAKE_MARKER", "GIT_ASKPASS", "FAKE_MARKER"));
        ChildProcess.filterEnvironment(env);
        assertEquals(Map.of("Path", "bin", "TEMP", "tmp"), env);
    }

    @Test
    void analysisNeverRunsAfterSourceDenial() {
        var service = new Analysis((request, workspace) -> {
            throw new Analysis.Failure("REPOSITORY_DENIED", ".", "拒绝");
        }, (request, workspace) -> fail("未授权请求执行了分析"));
        var result = service.run(new Analysis.Request("invalid", null, List.of(), Path.of("."), true));
        assertFalse(result.complete());
        assertEquals("REPOSITORY_DENIED", result.error().code());
        assertEquals(1, result.checks().size());
    }
}
