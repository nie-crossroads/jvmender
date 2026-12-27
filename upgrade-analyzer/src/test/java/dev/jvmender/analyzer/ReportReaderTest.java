package dev.jvmender.analyzer;

import dev.jvmender.core.Analysis;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReportReaderTest {
    @TempDir Path root;

    @Test
    void keepsMediatedVersionsOutOfSelectedPathsAndExpandsDuplicateSubtrees() throws Exception {
        var result = read("""
                <dependency id="g:a:jar" version="1" scope="compile">
                  <origin kind="parent" model="g:p:1" line="9"/>
                  <dependency id="g:x:jar" version="2" scope="compile" before="1">
                    <dependency id="g:y:jar" version="3" scope="compile"/>
                  </dependency>
                </dependency>
                <dependency id="g:b:jar" version="1" scope="compile">
                  <origin kind="parent" model="g:p:1" line="17"/>
                  <dependency id="g:x:jar" version="2" scope="compile" winner="2"/>
                </dependency>
                <dependency id="g:c:jar" version="1" scope="compile">
                  <origin kind="parent" model="g:p:1" line="21"/>
                  <dependency id="g:x:jar" version="4" scope="compile" winner="2"/>
                </dependency>
                """);
        var selected = result.components().get(3);
        assertEquals("g:x:jar", selected.artifact());
        assertEquals("2", selected.version());
        assertFalse(selected.direct());
        assertEquals(List.of(List.of("g:a:jar:1", "g:x:jar:2"), List.of("g:b:jar:1", "g:x:jar:2")), selected.paths());
        assertEquals(List.of("managed", "duplicate", "conflict"), selected.omitted().stream().map(o -> o.reason()).toList());
        assertEquals(List.of("g:c:jar:1", "g:x:jar:4"), selected.omitted().getLast().path());
        assertEquals("upstream", selected.managedBy().getFirst().kind());
        var nested = result.components().getLast();
        assertEquals("g:y:jar", nested.artifact());
        assertEquals(2, nested.paths().size());
        assertEquals(List.of("g:b:jar:1", "g:x:jar:2", "g:y:jar:3"), nested.paths().getLast());
    }

    @Test
    void incompleteEvidenceIsNeverReportedAsComplete() {
        var missing = assertThrows(Analysis.Failure.class, () -> read("""
                <dependency id="g:x:jar" version="1" scope="compile" winner="2"/>
                """));
        assertEquals("INCOMPLETE_GRAPH", missing.code);
        var unknown = assertThrows(Analysis.Failure.class, () -> read("""
                <dependency id="g:x:jar" version="1" scope="compile"/>
                """));
        assertEquals("VERSION_SOURCE_MISSING", unknown.code);
    }

    private Analysis.Result read(String graph) throws IOException, Analysis.Failure {
        Path report = Files.writeString(root.resolve("report.xml"),
                "<inventory><module path=\".\" id=\"g:example:1\">" + graph + "</module></inventory>");
        return new ReportReader(root).read(report, new Analysis.Request(".", null, List.of(), root, true));
    }
}
