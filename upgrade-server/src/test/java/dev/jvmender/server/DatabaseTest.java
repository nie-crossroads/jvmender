package dev.jvmender.server;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseTest {
    @Test
    void migratesOnceAndProtectsActiveJobs() throws Exception {
        try (var pg = EmbeddedPostgres.builder().setServerConfig("listen_addresses", "127.0.0.1").start();
             var app = SpringApplication.run(JvmenderApplication.class,
                     "--spring.config.location=classpath:/application.yml",
                     "--spring.datasource.url=" + pg.getJdbcUrl("postgres", "postgres"),
                     "--spring.datasource.username=postgres", "--spring.datasource.password=",
                     "--spring.flyway.enabled=true",
                     "--spring.flyway.url=" + pg.getJdbcUrl("postgres", "postgres"),
                     "--spring.flyway.user=postgres", "--spring.flyway.password=")) {
            assertEquals("jvmender", app.getEnvironment().getProperty("spring.application.name"));
            var flyway = app.getBean(Flyway.class);
            assertEquals("1", flyway.info().current().getVersion().toString());
            assertEquals(0, flyway.migrate().migrationsExecuted);
            var sql = app.getBean(JdbcTemplate.class);
            assertEquals(9, sql.queryForObject("""
                    SELECT count(*) FROM information_schema.tables
                    WHERE table_schema = 'codeupgrade' AND table_name <> 'flyway_schema_history'
                    """, Integer.class));

            var mapper = app.getBean(ProjectMapper.class);
            assertEquals(1, mapper.register("Demo", "https://git.example.com/team/demo.git", "main"));
            assertEquals(0, mapper.register("Demo", "https://git.example.com/team/demo.git", "main"));
            assertEquals(1, mapper.countProjects());
            String queue = """
                    INSERT INTO codeupgrade.upgrade_job (project_id,target_branch,kind,dedup_key,request)
                    SELECT id, default_branch, 'target', 'jdk-25', '{}' FROM codeupgrade.project
                    """;
            assertEquals(1, sql.update(queue));
            assertThrows(DuplicateKeyException.class, () -> sql.update(queue));
            sql.update("UPDATE codeupgrade.upgrade_job SET status = 'completed'");
            assertEquals(1, sql.update(queue));
        }
    }
}
