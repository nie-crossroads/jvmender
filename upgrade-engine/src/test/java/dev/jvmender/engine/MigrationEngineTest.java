package dev.jvmender.engine;

import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Execution;
import dev.jvmender.core.Plan;
import dev.jvmender.core.Plan.Change;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MigrationEngineTest {
    private static final String POM = "pom.xml";
    private static final String JAVA = "src/main/java/Example.java";
    private static final String CONFIG = "src/main/resources/application.properties";
    private static final String OLD = "server.max-http-header-size";
    private static final String NEW = "server.max-http-request-header-size";
    private static final String PLUGIN = "project/build/plugins/plugin[";
    private final Execution.Rewriter engine = new MigrationEngine();
    @TempDir Path root;

    @Test
    void profileUsesStructuralSelectorPreservingBomCommentsWhitespaceAndCrLf() throws Exception {
        String pom = "\uFEFF<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\r\n"
                + "  <properties><v>1</v></properties>\r\n"
                + "  <profiles><profile><id>prod</id><properties><v>1</v></properties></profile>\r\n"
                + "  <profile><id>dev</id><properties><!-- <v>1</v> --><v> 1 </v></properties></profile></profiles>\r\n"
                + "</project>\r\n";
        var file = write(POM, pom);
        twice(new Change("property", POM, "project/profiles/profile[dev]/properties/v", 4, "1", "2"));
        assertEquals(pom.replace("> 1 <", "> 2 <"), Files.readString(file));
    }

    @Test
    void exactCoordinatesIdentifyImportedBomParentAndManagedOrDirectDependency() throws Exception {
        String pom = """
                <project>
                  <parent><groupId>a</groupId><artifactId>b</artifactId><version>1</version></parent>
                  <dependencyManagement><dependencies>
                    <dependency><groupId>g</groupId><artifactId>lib</artifactId><version>1</version></dependency>
                    <dependency><groupId>g</groupId><artifactId>bom</artifactId><version>1</version><type>pom</type><scope>import</scope></dependency>
                  </dependencies></dependencyManagement>
                  <dependencies><dependency><groupId>g</groupId><artifactId>lib</artifactId><version>1</version></dependency></dependencies>
                </project>
                """;
        var file = write(POM, pom);
        twice(new Change("parentReference", POM, "project/parent/version", 2, "1", "2"),
                new Change("management", POM, "project/dependencyManagement/dependencies/dependency[g:lib]/version", 4, "1", "3"),
                new Change("import", POM, "project/dependencyManagement/dependencies/dependency[g:bom]/version", 5, "1", "4"),
                new Change("direct", POM, "project/dependencies/dependency[g:lib]/version", 7, "1", "5"));
        for (int i = 2; i <= 5; i++) pom = pom.replaceFirst(">1<", ">" + i + "<");
        assertEquals(pom, Files.readString(file));
    }

    @Test
    void bootChangesOnlyDeclaredParentPluginCompilerTestJdkAndLastImage() throws Exception {
        String pom = """
                <project>
                  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>2.5.15</version></parent>
                  <properties><java.version>1.8</java.version></properties>
                  <build><plugins>
                    <plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId><version>2.5.15</version></plugin>
                    <plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.4</version>
                      <configuration><jdkToolchain><version>8</version></jdkToolchain></configuration>
                    </plugin>
                  </plugins></build>
                </project>
                """;
        var file = write(POM, pom);
        var docker = write("Dockerfile", "FROM eclipse-temurin:8-jre AS build\nFROM eclipse-temurin:8-jre\n");
        twice(new Change("bootParent", POM, "project/parent/version", 2, "2.5.15", "2.7.18"),
                new Change("bootPlugin", POM, PLUGIN + "org.springframework.boot:spring-boot-maven-plugin]/version", 5, "2.5.15", "2.7.18"));
        twice(new Change("javaTarget", POM, "project/properties/java.version", 3, "1.8", "17"),
                new Change("testJdk", POM, PLUGIN + "org.apache.maven.plugins:maven-surefire-plugin]/configuration/jdkToolchain/version", 7, "8", "17"),
                new Change("runtime", "Dockerfile", "FROM", 2, "eclipse-temurin:8-jre", "eclipse-temurin:17-jre"));
        assertEquals(pom.replace("2.5.15", "2.7.18").replace(">1.8<", ">17<").replace(">8<", ">17<"), Files.readString(file));
        assertEquals("FROM eclipse-temurin:8-jre AS build\nFROM eclipse-temurin:17-jre\n", Files.readString(docker));
    }

    @Test
    void servletTypeSymbolsExcludeJdbcCommentsAndStringsEvenOnTheSameLine() throws Exception {
        String source = """
                import javax.servlet.http.HttpServletRequest;
                import javax.servlet.*;
                import javax.sql.DataSource;
                class Example {
                    javax /* keep */ .servlet.Servlet a; javax.servlet.Servlet b;
                    String message = "javax.servlet.Servlet"; // javax.servlet.Servlet
                }
                """;
        var file = write(JAVA, source);
        twice(servlet(1, "javax.servlet.http.HttpServletRequest"), servlet(2, "javax.servlet.*"),
                servlet(5, "javax.servlet.Servlet"));
        assertEquals(source.replace("import javax.servlet", "import jakarta.servlet").replace("javax /*", "jakarta /*")
                .replace("javax.servlet.Servlet b", "jakarta.servlet.Servlet b"), Files.readString(file));
    }

    @Test
    void variableNamedLikePackageIsNotATypeReference() throws Exception {
        String source = "class Example { Example servlet; int Foo; int read(Example javax) { return javax.servlet.Foo; } }";
        var file = write(JAVA, source);
        reject("REWRITE_MISMATCH", servlet(1, "javax.servlet.Foo"));
        assertEquals(source, Files.readString(file));
    }

    @Test
    void propertiesIgnoreValuesCommentsAndContinuationLinesAndRejectCollisions() throws Exception {
        String source = "# " + OLD + "=42\r\nother=x\\\r\n" + OLD + "=1\r\n  " + OLD + " : 16KB\r\n";
        var file = write(CONFIG, source);
        var change = new Change("configKey", CONFIG, OLD, 4, OLD, NEW);
        twice(change);
        assertEquals(source.replace(OLD + " :", NEW + " :"), Files.readString(file));
        write(CONFIG, source + NEW + "=1");
        reject("REWRITE_MISMATCH", change);
    }

    @Test
    void staleAmbiguousOrMalformedInputLeavesAllFilesUntouched() throws Exception {
        var docker = write("Dockerfile", "FROM eclipse-temurin:8-jre");
        var first = new Change("runtime", "Dockerfile", "FROM", 1, "eclipse-temurin:8-jre", "eclipse-temurin:17-jre");
        var second = new Change("property", POM, "project/properties/v", 1, "1", "2");
        for (String pom : List.of("<project><properties><v>3</v></properties></project>",
                "<project><properties><v>1</v><v>1</v></properties></project>",
                "<project>\n<properties><v>1</v></properties></project>",
                "<project><properties><v>1<!--comment--></v></properties></project>",
                "<!DOCTYPE project><project><properties><v>1</v></properties></project>")) {
            var file = write(POM, pom);
            reject("REWRITE_MISMATCH", first, second);
            assertEquals(pom, Files.readString(file));
            assertEquals("FROM eclipse-temurin:8-jre", Files.readString(docker));
        }
    }

    @Test
    void traversalSensitivePathsAndScriptsAreRejected() throws Exception {
        write(POM, "<project><properties><v>1</v></properties></project>");
        write("build.sh", "noop");
        for (String path : List.of("../pom.xml", "/pom.xml", "x/../pom.xml", "dir\\pom.xml",
                ".github/pom.xml", "target/pom.xml", "C:/pom.xml", "build.sh")) {
            reject("UNSAFE_PATH", new Change("property", path, "project/properties/v", 1, "1", "2"));
        }
    }

    private static Change servlet(int line, String type) {
        return new Change("servletApi", JAVA, "type[" + type + "]", line, type, type.replace("javax", "jakarta"));
    }

    private Path write(String name, String source) throws IOException {
        var file = root.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, source);
    }

    private Plan.Step step(Change... changes) {
        return new Plan.Step("step", List.of(), List.of("."), List.of(), List.of(changes), List.of());
    }

    private void twice(Change... changes) throws IOException, Failure {
        var step = step(changes);
        engine.rewrite(root, step);
        engine.rewrite(root, step);
    }

    private void reject(String code, Change... changes) {
        assertEquals(code, assertThrows(Failure.class, () -> engine.rewrite(root, step(changes))).code);
    }
}
