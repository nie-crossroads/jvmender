package dev.jvmender.server;

import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;

/** Explicit, read-only catalog lookup. No user prompts, repository data or database connection. */
final class ModelCatalogCheck {
    private final String model;
    private final HttpRequest request;

    private ModelCatalogCheck(String model, HttpRequest request) {
        this.model = model;
        this.request = request;
    }

    static ModelCatalogCheck load(Resource config) {
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(config);
        var values = Objects.requireNonNull(yaml.getObject());
        // Select one complete namespace. Never send a legacy key to a newly configured URL.
        var prefix = values.stringPropertyNames().stream().anyMatch(name -> name.startsWith("jvmender.ai."))
                ? "jvmender.ai." : "codeupgrade.ai.";
        var base = URI.create(values.getProperty(prefix + "base-url", "").strip());
        var key = values.getProperty(prefix + "api-key", "").strip();
        var model = values.getProperty(prefix + "model", "").strip();
        if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null
                || base.getUserInfo() != null || base.getRawQuery() != null || base.getFragment() != null
                || key.isBlank() || model.isBlank()) {
            throw new IllegalArgumentException("Invalid local model settings");
        }
        var endpoint = URI.create(base.toString().replaceFirst("/+$", "") + "/models");
        var request = HttpRequest.newBuilder(endpoint).GET()
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + key).build();
        return new ModelCatalogCheck(model, request);
    }

    boolean listedIn(String response) {
        var data = JsonMapper.shared().readTree(response).path("data");
        if (!data.isArray()) {
            throw new IllegalArgumentException("Expected a model list");
        }
        for (var item : data) {
            if (model.equals(item.path("id").asString(""))) {
                return true;
            }
        }
        return false;
    }

    static int run() {
        ModelCatalogCheck check;
        try {
            check = load(new FileSystemResource(".local/secrets/application-local.yml"));
        } catch (RuntimeException e) {
            // Exception messages from YAML parsers may include the source line.
            System.err.println("Check jvmender.ai.base-url, api-key and model in the local YAML.");
            return 2;
        }
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10)).build()) {
            var response = client.send(check.request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                System.err.println("Model catalog returned HTTP " + response.statusCode());
                return 3;
            }
            if (!check.listedIn(response.body())) {
                System.err.println("Configured model was not listed by the provider.");
                return 4;
            }
            System.out.println("Configured model found in catalog. No inference request sent.");
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Model catalog check interrupted.");
        } catch (IOException e) {
            System.err.println("Model catalog connection failed: " + e.getClass().getSimpleName());
        } catch (RuntimeException e) {
            System.err.println("Cannot parse the provider's model catalog.");
        }
        return 3;
    }
}
