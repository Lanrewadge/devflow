package com.devflow.audit;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AuditLog {

    public record Entry(long id, OffsetDateTime occurredAt, String actorEmail, String action,
                        String targetType, String targetId, Map<String, Object> details) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public AuditLog(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // Written in the caller's transaction, so an action and its audit record commit or roll back together
    public void record(UUID actorId, UUID teamId, String action, String targetType, Object targetId, Map<String, ?> details) {
        jdbc.sql("""
                        INSERT INTO audit_logs (actor_id, team_id, action, target_type, target_id, details)
                        VALUES (:actor, :team, :action, :type, :target, CAST(:details AS jsonb))
                        """)
                .param("actor", actorId)
                .param("team", teamId)
                .param("action", action)
                .param("type", targetType)
                .param("target", String.valueOf(targetId))
                .param("details", json.writeValueAsString(details))
                .update();
    }

    @SuppressWarnings("unchecked")
    public List<Entry> forTeam(UUID teamId, Long before, int limit) {
        return jdbc.sql("""
                        SELECT a.id, a.occurred_at, u.email, a.action, a.target_type, a.target_id, a.details::text AS details
                        FROM audit_logs a LEFT JOIN users u ON u.id = a.actor_id
                        WHERE a.team_id = :team AND (CAST(:before AS bigint) IS NULL OR a.id < :before)
                        ORDER BY a.id DESC
                        LIMIT :limit
                        """)
                .param("team", teamId)
                .param("before", before)
                .param("limit", Math.clamp(limit, 1, 200))
                .query((rs, n) -> new Entry(rs.getLong("id"), rs.getObject("occurred_at", OffsetDateTime.class),
                        rs.getString("email"), rs.getString("action"), rs.getString("target_type"), rs.getString("target_id"),
                        json.readValue(rs.getString("details"), Map.class)))
                .list();
    }
}
