package dev.jvmender.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class JvmenderApplication {
    public static void main(String[] args) {
        // Model verification must not start Spring's database auto-configuration.
        if (args.length == 1 && "--check-model".equals(args[0])) {
            System.exit(ModelCatalogCheck.run());
            return;
        }
        // The initial server module provides one-shot diagnostics.
        try (var context = SpringApplication.run(JvmenderApplication.class, args)) {
            var mapper = context.getBean(ProjectMapper.class);
            System.out.printf("jvmender database ready. Registered projects: %d%n", mapper.countProjects());
        }
    }
}
