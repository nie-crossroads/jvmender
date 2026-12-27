package dev.jvmender.server;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ModelCatalogCheckTest {
    private static ByteArrayResource settings(String url) {
        return new ByteArrayResource("""
                jvmender:
                  ai:
                    base-url: '%s'
                    model: example-model
                    api-key: placeholder
                """.formatted(url).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void matchesOnlyExactModelIds() {
        var check = ModelCatalogCheck.load(settings("https://models.example.org/v1/"));
        assertTrue(check.listedIn("""
                {"data":[{"id":"other"},{"id":"example-model"}]}
                """));
        assertFalse(check.listedIn("""
                {"data":[{"id":"example-model-v2"}]}
                """));
        assertThrows(IllegalArgumentException.class, () -> check.listedIn("{}"));
    }

    @Test
    void honorsLegacySettingsWithoutMixingCredentials() {
        String oldSettings = """
                codeupgrade:
                  ai:
                    base-url: https://old.example.org/v1
                    model: legacy-model
                    api-key: placeholder
                """;
        var legacy = ModelCatalogCheck.load(new ByteArrayResource(oldSettings.getBytes(StandardCharsets.UTF_8)));
        assertTrue(legacy.listedIn("""
                {"data":[{"id":"legacy-model"}]}
                """));
        String mixed = oldSettings + """
                jvmender:
                  ai:
                    base-url: https://new.example.org/v1
                    model: example-model
                """;
        assertThrows(IllegalArgumentException.class, () -> ModelCatalogCheck.load(
                new ByteArrayResource(mixed.getBytes(StandardCharsets.UTF_8))));
        var current = ModelCatalogCheck.load(new ByteArrayResource(
                (mixed + "    api-key: current-placeholder\n").getBytes(StandardCharsets.UTF_8)));
        assertTrue(current.listedIn("""
                {"data":[{"id":"example-model"}]}
                """));
    }

    @Test
    void rejectsInsecureOrAmbiguousBaseUrls() {
        for (var url : new String[]{"http://models.example.org/v1", "https://user@models.example.org/v1",
                "https://models.example.org/v1?debug=true", "https://models.example.org/v1#suffix"}) {
            assertThrows(IllegalArgumentException.class, () -> ModelCatalogCheck.load(settings(url)));
        }
    }
}
