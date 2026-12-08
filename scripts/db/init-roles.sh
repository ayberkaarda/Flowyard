#!/bin/sh
# Creates the database roles Flowyard uses (run once by the postgres image on an empty data volume):
#   flowyard_owner  owns the schema; the API runs the Flyway migrations with it. Not a superuser.
#   flowyard_app    what the API and the workers connect with at runtime: read and write rows of the application
#                   tables, nothing else (no DDL, no TRUNCATE, no Flyway history, no temporary tables, no other
#                   databases).
# The bootstrap superuser (POSTGRES_USER) is used only here and by the healthcheck.
set -eu

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
    -v db="$POSTGRES_DB" \
    -v owner_password="$FLOWYARD_DB_OWNER_PASSWORD" \
    -v app_password="$FLOWYARD_DB_APP_PASSWORD" <<'SQL'
CREATE ROLE flowyard_owner LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    PASSWORD :'owner_password';
CREATE ROLE flowyard_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    PASSWORD :'app_password';

ALTER DATABASE :"db" OWNER TO flowyard_owner;
REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"db" TO flowyard_app;
-- The maintenance databases are not for the services (the superuser keeps access).
REVOKE CONNECT, TEMPORARY ON DATABASE postgres FROM PUBLIC;
REVOKE CONNECT, TEMPORARY ON DATABASE template1 FROM PUBLIC;

ALTER SCHEMA public OWNER TO flowyard_owner;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO flowyard_app;

-- Rows of the tables the owner creates later (the Flyway migrations): read and write, nothing else. Sequences only
-- for nextval (bigserial ids). Functions keep PostgreSQL's default EXECUTE for PUBLIC (the triggers use them).
-- Flyway's history table is excluded again after every migrate (api/.../db/migration/afterMigrate.sql).
ALTER DEFAULT PRIVILEGES FOR ROLE flowyard_owner IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO flowyard_app;
ALTER DEFAULT PRIVILEGES FOR ROLE flowyard_owner IN SCHEMA public
    GRANT USAGE ON SEQUENCES TO flowyard_app;
SQL
