package dev.jvmender.analyzer;

import dev.jvmender.core.Analysis;
import dev.jvmender.core.Inventory;
import dev.jvmender.core.Inventory.Declaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SourceEvidenceTest {
    @TempDir Path root;

    @Test
    void modelReferencesRequireAnActiveLocalDeclarationAndMavensSelectedVersion() throws Exception {
        Files.createDirectories(root.resolve("app"));
        Files.writeString(root.resolve("app/pom.xml"), """
                <project>
                  <parent><groupId>g</groupId><artifactId>base</artifactId><version>3.0.1</version></parent>
                  <profiles>
                    <profile><id>test</id><dependencyManagement><dependencies>
                      <dependency><groupId>g</groupId><artifactId>bom</artifactId>
                        <scope>import</scope><version>1.2.3</version></dependency>
                    </dependencies></dependencyManagement></profile>
                    <profile><id>prod</id>
                      <properties><bom.version>1.2.3</bom.version></properties>
                      <dependencyManagement><dependencies>
                        <dependency><groupId>g</groupId><artifactId>bom</artifactId>
                          <scope>import</scope><version>${bom.version}</version></dependency>
                        <dependency><groupId>g</groupId><artifactId>other</artifactId>
                          <scope>import</scope><version>${bom.version}-suffix</version></dependency>
                      </dependencies></dependencyManagement>
                    </profile>
                  </profiles>
                </project>
                """);
        String metadata = """
                <pom file="app/pom.xml" profiles="prod"/>
                <property name="bom.version" file="app/pom.xml" line="9"/>
                <managedModel id="g:bom:1.2.3"/>
                <managedModel id="g:other:1.2.3"/>
                """;
        var references = read(metadata, "externalParent=\"g:base:3.0.1\"").evidence();
        assertEquals(List.of(
                new Declaration("parentVersion", "app/pom.xml", "g:base", "project/parent/version", 2, "3.0.1"),
                new Declaration("bomVersion", "app/pom.xml", "g:bom",
                        "project/profiles/profile[prod]/properties/bom.version", 9, "1.2.3")), references);
        assertTrue(read(metadata.replace("g:bom:1.2.3", "g:bom:2.0.0"), "externalParent=\"g:base:3.0.2\"")
                .evidence().isEmpty());
    }

    @Test
    void findsExplicitBuildDeclarationsAndOnlyTheActiveProperty() throws Exception {
        Files.createDirectories(root.resolve("app"));
        Files.writeString(root.resolve("app/pom.xml"), """
                <project>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>2.5.15</version>
                  </parent>
                  <properties><java.version>11</java.version></properties>
                  <profiles><profile><id>legacy</id><properties>
                    <java.version>1.8</java.version>
                  </properties></profile></profiles>
                  <build><plugins>
                    <plugin>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-maven-plugin</artifactId>
                      <version>2.5.15</version>
                    </plugin>
                    <plugin>
                      <artifactId>maven-surefire-plugin</artifactId>
                      <configuration><jdkToolchain><version>8</version></jdkToolchain></configuration>
                    </plugin>
                    <plugin><groupId>other</groupId><artifactId>spring-boot-maven-plugin</artifactId><version>9.0.0</version></plugin>
                  </plugins></build>
                </project>
                """);
        String metadata = """
                <pom file="app/pom.xml"/>
                <property name="java.version" file="app/pom.xml" line="9"/>
                """;
        String parent = "org.springframework.boot:spring-boot-starter-parent";
        String resolved = "externalParent=\"" + parent + ":2.5.15\" bootPlugin=\"2.5.15\"";
        var module = read(metadata, resolved);
        assertTrue(module.evidence().contains(new Declaration("parentVersion", "app/pom.xml", parent,
                "project/parent/version", 5, "2.5.15")));
        var evidence = module.evidence().stream().filter(d -> !d.kind().equals("parentVersion")).toList();
        assertEquals(List.of("bootParent", "javaTarget", "bootPlugin", "testJdk"),
                evidence.stream().map(Declaration::kind).toList());
        assertEquals(List.of("2.5.15", "1.8", "2.5.15", "8"), evidence.stream().map(Declaration::raw).toList());
        assertEquals(List.of(5, 9, 15, 19), evidence.stream().map(Declaration::line).toList());
        assertEquals("project/profiles/profile[legacy]/properties/java.version", evidence.get(1).locator());
        assertTrue(evidence.stream().allMatch(d -> d.file().equals("app/pom.xml") && d.model().equals("g:app:1")));
        var mismatch = read(metadata, resolved.replace("2.5.15", "2.7.18"));
        assertEquals(List.of("javaTarget", "testJdk"), mismatch.evidence().stream().map(Declaration::kind).toList());
    }

    @Test
    void prefersEffectiveReleaseOverCoincidentallyEqualVersionProperties() throws Exception {
        Files.createDirectories(root.resolve("app"));
        Files.writeString(root.resolve("app/pom.xml"), """
                <project><properties>
                  <java.version>1.8</java.version>
                  <maven.compiler.release>1.8</maven.compiler.release>
                </properties>
                <build><plugins><plugin>
                  <artifactId>maven-compiler-plugin</artifactId>
                  <configuration><target>1.8</target></configuration>
                </plugin></plugins></build></project>
                """);
        var module = read("""
                <pom file="app/pom.xml"/>
                <property name="java.version" file="app/pom.xml" line="2"/>
                <property name="maven.compiler.release" file="app/pom.xml" line="3"/>
                """);
        assertEquals(List.of(new Declaration("javaTarget", "app/pom.xml", "g:app:1",
                "project/properties/maven.compiler.release", 3, "1.8")), module.evidence());
    }

    @Test
    void ignoresCommentsStringsAndPropertyValuesAndKeepsRuntimeAndSqlSeparate() throws Exception {
        Path java = Files.createDirectories(root.resolve("app/src/main/java"));
        Path resources = Files.createDirectories(root.resolve("app/src/main/resources"));
        Files.writeString(java.resolve("Controller.java"), """
                import javax.servlet.http.HttpServletRequest;
                // import javax.servlet.Servlet;
                import javax.sql.DataSource;
                class Controller {
                    String marker = "javax.servlet.FAKE_MARKER";
                    /* javax.sql.FAKE_MARKER */
                    javax.servlet.http.HttpServletResponse response;
                }
                """);
        Files.writeString(resources.resolve("application.properties"), """
                # server.max-http-header-size=FAKE_MARKER
                another=\\
                  server.max-http-header-size=FAKE_MARKER
                server.max-http-header-size : FAKE_MARKER
                """);
        Path docker = Files.writeString(root.resolve("app/Dockerfile"),
                "FROM eclipse-temurin:17-jdk AS builder\nFROM eclipse-temurin:8-jre\n");
        var first = read("");
        assertEquals(first, read(""));
        assertEquals("eclipse-temurin:8-jre", first.runtime());
        assertEquals(List.of("runtime", "servletApi", "sqlApi", "servletApi", "configKey"),
                first.evidence().stream().map(Declaration::kind).toList());
        assertEquals(List.of("eclipse-temurin:8-jre", "javax.servlet.http.HttpServletRequest",
                        "javax.sql.DataSource", "javax.servlet.http.HttpServletResponse", "server.max-http-header-size"),
                first.evidence().stream().map(Declaration::raw).toList());
        assertEquals(List.of(2, 1, 3, 7, 4), first.evidence().stream().map(Declaration::line).toList());
        assertFalse(first.toString().contains("FAKE_MARKER"));
        assertFalse(first.toString().contains(root.toString()));
        Files.writeString(docker, "FROM eclipse-temurin:17-jdk AS builder\nFROM scratch\n");
        assertEquals("unknown", read("").runtime());
    }

    @Test
    void reportsOnlyTheFirstErrorLocationForAnUnparsedFileAndKeepsOtherEvidence() throws Exception {
        Path java = Files.createDirectories(root.resolve("app/src/main/java"));
        Files.writeString(java.resolve("Broken.java"), """
                import javax.servlet.http.HttpServletRequest;
                class Broken {
                    int FAKE_MARKER = ;
                    int another = ;
                }
                """);
        Files.writeString(java.resolve("Valid.java"), "import javax.sql.DataSource;\nclass Valid {}\n");
        var module = read("");
        assertEquals(List.of(
                new Declaration("javaParseError", "app/src/main/java/Broken.java", "g:app:1",
                        "compilationUnit", 3, "unparsed"),
                new Declaration("sqlApi", "app/src/main/java/Valid.java", "g:app:1",
                        "type[javax.sql.DataSource]", 1, "javax.sql.DataSource")
        ), module.evidence());
        assertFalse(module.toString().contains("FAKE_MARKER"));
    }

    private Inventory.Module read(String metadata) throws Exception {
        return read(metadata, "");
    }

    private Inventory.Module read(String metadata, String attributes) throws Exception {
        Path report = Files.writeString(root.resolve("report.xml"),
                "<inventory><module path=\"app\" id=\"g:app:1\" compile=\"1.8\" test=\"8\" " + attributes + ">"
                        + metadata + "</module></inventory>");
        return new ReportReader(root).read(report, new Analysis.Request(".", null, List.of(), root, true))
                .modules().getFirst();
    }
}
