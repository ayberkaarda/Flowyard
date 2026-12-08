-- Flyway callback, run after every migrate by the migrating role (the schema owner). Not a versioned migration.
--
-- Default privileges give the runtime role (flowyard_app in docker compose, see scripts/db/init-roles.sh) access to
-- every table the owner creates, which includes Flyway's own history table. Only the migrating role needs it, so
-- every grant on it to another role is revoked again. Without such grants (a single database user) this does nothing.
DO $$
DECLARE
    grantee_name text;
BEGIN
    FOR grantee_name IN
        SELECT DISTINCT g.grantee FROM information_schema.role_table_grants g
        WHERE g.table_schema = current_schema() AND g.table_name = 'flyway_schema_history'
          AND g.grantee <> current_user
    LOOP
        IF grantee_name = 'PUBLIC' THEN
            REVOKE ALL ON TABLE flyway_schema_history FROM PUBLIC;
        ELSE
            EXECUTE format('REVOKE ALL ON TABLE flyway_schema_history FROM %I', grantee_name);
        END IF;
    END LOOP;
END $$;
