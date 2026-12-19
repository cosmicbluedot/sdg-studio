package dev.sdg.server.webhooks;

import dev.sdg.core.security.SecretCipher;
import dev.sdg.server.webhooks.WebhookModels.StoredWebhook;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * JDBC implementation of {@link WebhookStore} backed by {@code sdg_webhooks}.
 */
public class JdbcWebhookStore implements WebhookStore {

    private static final TypeReference<List<String>> LIST_STRING = new TypeReference<>() {};
    private final JdbcClient jdbc;
    private final SecretCipher secretCipher;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public JdbcWebhookStore(JdbcClient jdbc) {
        this(jdbc, SecretCipher.noop());
    }

    public JdbcWebhookStore(JdbcClient jdbc, SecretCipher secretCipher) {
        this.jdbc = jdbc;
        this.secretCipher = secretCipher != null ? secretCipher : SecretCipher.noop();
    }

    @Override
    public List<StoredWebhook> listByProject(String projectName) {
        return jdbc.sql("""
                SELECT webhook_id, project_name, target_url, signing_secret, events_json, enabled, created_by, created_at, updated_at
                FROM sdg_webhooks
                WHERE project_name = :project
                ORDER BY created_at DESC
                """)
                .param("project", projectName)
                .query(this::mapRow)
                .list();
    }

    @Override
    public Optional<StoredWebhook> findById(String projectName, String webhookId) {
        return jdbc.sql("""
                SELECT webhook_id, project_name, target_url, signing_secret, events_json, enabled, created_by, created_at, updated_at
                FROM sdg_webhooks
                WHERE project_name = :project AND webhook_id = :id
                """)
                .param("project", projectName)
                .param("id", webhookId)
                .query(this::mapRow)
                .optional();
    }

    @Override
    public void save(StoredWebhook w) {
        String eventsJson = mapper.writeValueAsString(w.events());
        String storedSecret = secretCipher.encrypt(w.signingSecret(), aad(w.projectName(), w.webhookId()));
        int updated = jdbc.sql("""
                UPDATE sdg_webhooks
                SET target_url = :url, signing_secret = :secret, events_json = :events,
                    enabled = :enabled, updated_at = :updatedAt
                WHERE project_name = :project AND webhook_id = :id
                """)
                .param("url", w.targetUrl())
                .param("secret", storedSecret)
                .param("events", eventsJson)
                .param("enabled", w.enabled())
                .param("updatedAt", w.updatedAt().toEpochMilli())
                .param("project", w.projectName())
                .param("id", w.webhookId())
                .update();
        if (updated == 0) {
            jdbc.sql("""
                    INSERT INTO sdg_webhooks
                      (webhook_id, project_name, target_url, signing_secret, events_json, enabled, created_by, created_at, updated_at)
                    VALUES
                      (:id, :project, :url, :secret, :events, :enabled, :createdBy, :createdAt, :updatedAt)
                    """)
                    .param("id", w.webhookId())
                    .param("project", w.projectName())
                    .param("url", w.targetUrl())
                    .param("secret", storedSecret)
                    .param("events", eventsJson)
                    .param("enabled", w.enabled())
                    .param("createdBy", w.createdBy())
                    .param("createdAt", w.createdAt().toEpochMilli())
                    .param("updatedAt", w.updatedAt().toEpochMilli())
                    .update();
        }
    }

    @Override
    public boolean delete(String projectName, String webhookId) {
        return jdbc.sql("DELETE FROM sdg_webhooks WHERE project_name = :project AND webhook_id = :id")
                .param("project", projectName)
                .param("id", webhookId)
                .update() > 0;
    }

    @Override
    public void deleteByProject(String projectName) {
        jdbc.sql("DELETE FROM sdg_webhooks WHERE project_name = :project")
                .param("project", projectName)
                .update();
    }

    private StoredWebhook mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String rawEvents = rs.getString("events_json");
        List<String> events = rawEvents != null && !rawEvents.isBlank()
                ? mapper.readValue(rawEvents, LIST_STRING)
                : List.of();
        String webhookId = rs.getString("webhook_id");
        String projectName = rs.getString("project_name");
        String signingSecret = secretCipher.decrypt(rs.getString("signing_secret"), aad(projectName, webhookId));
        return new StoredWebhook(
                webhookId,
                projectName,
                rs.getString("target_url"),
                signingSecret,
                List.copyOf(events),
                rs.getBoolean("enabled"),
                rs.getString("created_by"),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                Instant.ofEpochMilli(rs.getLong("updated_at"))
        );
    }

    private static String aad(String projectName, String webhookId) {
        return "sdg_webhooks:" + projectName + ":" + webhookId;
    }
}
