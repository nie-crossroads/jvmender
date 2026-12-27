package dev.jvmender.planner;

import dev.jvmender.core.Plan.Rule;

import java.util.List;

final class Rules {
    static final String VERSION = "p3-1";
    static final String BOOT = "org.springframework.boot:spring-boot-starter-parent";
    static final String PLUGIN = "org.springframework.boot:spring-boot-maven-plugin";
    static final String BRIDGE = "2.7.18";
    private static final String GUIDE = "https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-3.0-Migration-Guide";

    static final Rule POLICY = rule("snapshot", "所有目标",
            "精确版本保持原值，版本线按 Maven 顺序选允许仓库内最高可解析补丁。必须同时满足仓库策略。",
            "jvmender:planning/policy-v1");
    static final Rule CONTROL = rule("maven-control", "直接依赖、管理声明及本地引用的外部 parent 和 BOM",
            "只改生效的本地版本或属性。按 parent 或 BOM 自身坐标指定目标，不能用被管理组件的版本替代。",
            "https://maven.apache.org/pom.html#Dependency_Management");
    static final Rule BOOT3 = rule("boot3-jdk", "Spring Boot 3.5.x",
            "Spring Boot 3.5 要求 Java 17 或更高及 Maven 3.6.3 或更高。本次跨版本规则只覆盖目标 JDK 17。",
            "https://docs.spring.io/spring-boot/3.5/system-requirements.html");
    static final Rule TRANSITION = rule("boot27-bridge", "Spring Boot 2.5.x 升级到 3.5.x",
            "核对 Boot 组件的版本来源及策略范围，先将 parent 和插件对齐到 2.7.18，在兼容 Java 8 与 17 的过渡版本切换工具链。",
            "https://docs.spring.io/spring-boot/docs/2.7.18/reference/html/getting-started.html");
    static final Rule JAKARTA = rule("jakarta-servlet", "Spring Boot 2.7 到 3.x",
            "迁移 Servlet 引用，更新请求头上限配置并复核响应头行为。逐版检查 3.0 至 3.5 的迁移说明。", GUIDE);
    static final Rule SQL = rule("jdk-sql", "Java 17",
            "javax.sql 由 JDK 的 java.sql 模块提供，保留原引用。",
            "https://docs.oracle.com/en/java/javase/17/docs/api/java.sql/javax/sql/DataSource.html");
    static final List<Rule> ALL = List.of(POLICY, CONTROL, BOOT3, TRANSITION, JAKARTA, SQL);

    private Rules() {}

    private static Rule rule(String id, String scope, String basis, String source) {
        return new Rule(id, VERSION, scope, basis, source, "2026-12-27");
    }
}
