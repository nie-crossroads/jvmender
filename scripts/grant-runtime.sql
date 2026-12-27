-- Apply after Flyway V1 as the owner of the dedicated CodeUpgrade database.
-- The runtime role never owns the schema, DDL or the migration history.
GRANT CONNECT ON DATABASE codeupgrade TO codeupgrade_app;
GRANT USAGE ON SCHEMA codeupgrade TO codeupgrade_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON
    codeupgrade.project, codeupgrade.inventory, codeupgrade.component,
    codeupgrade.feed_state, codeupgrade.advisory, codeupgrade.finding,
    codeupgrade.upgrade_job, codeupgrade.job_finding
    TO codeupgrade_app;
GRANT SELECT, INSERT ON codeupgrade.job_event TO codeupgrade_app;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA codeupgrade TO codeupgrade_app;
ALTER ROLE codeupgrade_app IN DATABASE codeupgrade SET search_path = pg_catalog, codeupgrade;
