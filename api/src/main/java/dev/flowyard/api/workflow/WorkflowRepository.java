package dev.flowyard.api.workflow;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Access to {@code workflow_def}. Definitions are passed around as jsonb text. */
@Repository
public class WorkflowRepository {

    /** One stored definition version. */
    public record StoredWorkflow(UUID id, String name, int version, String definition, OffsetDateTime createdAt) {
    }

    /** One line of the workflow list. */
    public record WorkflowSummary(String name, int latestVersion, int versionCount, OffsetDateTime updatedAt) {
    }

    /** Version metadata without the definition body. */
    public record VersionInfo(UUID id, int version, OffsetDateTime createdAt) {
    }

    private static final String COLUMNS = "id, name, version, definition::text AS definition, created_at";

    private final JdbcClient jdbc;

    public WorkflowRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes concurrent version allocation for one name until the transaction ends. */
    public void lockName(String name) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:name))").param("name", name).query().listOfRows();
    }

    public Optional<StoredWorkflow> findLatest(String name) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM workflow_def WHERE name = :name ORDER BY version DESC LIMIT 1")
                .param("name", name)
                .query(StoredWorkflow.class)
                .optional();
    }

    public Optional<StoredWorkflow> find(String name, int version) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM workflow_def WHERE name = :name AND version = :version")
                .param("name", name)
                .param("version", version)
                .query(StoredWorkflow.class)
                .optional();
    }

    /** The JSON as a jsonb column stores and returns it (numbers and spacing normalised), without writing anything. */
    public String asStored(String definitionJson) {
        return jdbc.sql("SELECT CAST(:definition AS jsonb)::text")
                .param("definition", definitionJson)
                .query(String.class)
                .single();
    }

    /** True when the stored definition equals the given JSON (jsonb equality ignores key order and spacing). */
    public boolean sameDefinition(UUID id, String definitionJson) {
        return jdbc.sql("SELECT definition = CAST(:definition AS jsonb) FROM workflow_def WHERE id = :id")
                .param("definition", definitionJson)
                .param("id", id)
                .query(Boolean.class)
                .single();
    }

    public StoredWorkflow insert(String name, int version, String definitionJson) {
        return jdbc.sql("INSERT INTO workflow_def (name, version, definition) VALUES (:name, :version, "
                        + "CAST(:definition AS jsonb)) RETURNING " + COLUMNS)
                .param("name", name)
                .param("version", version)
                .param("definition", definitionJson)
                .query(StoredWorkflow.class)
                .single();
    }

    public List<WorkflowSummary> listSummaries() {
        return jdbc.sql("""
                        SELECT name, max(version) AS latest_version, count(*) AS version_count,
                               max(created_at) AS updated_at
                        FROM workflow_def GROUP BY name ORDER BY name""")
                .query(WorkflowSummary.class)
                .list();
    }

    public List<VersionInfo> listVersions(String name) {
        return jdbc.sql("SELECT id, version, created_at FROM workflow_def WHERE name = :name ORDER BY version DESC")
                .param("name", name)
                .query(VersionInfo.class)
                .list();
    }
}
