package com.devflow.workflows;

import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import com.devflow.teams.TeamRole;
import com.devflow.teams.TeamService;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class WorkflowService {

    public static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED");

    public record Job(UUID id, String status, boolean requiresApproval, String workspace, String planSummary, String error) {
    }

    public record Workflow(UUID id, String type, String status, String team, UUID projectId, String project,
                           UUID environmentId, String environment, Job provisioningJob, int attempts, String lastError,
                           OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    private final JdbcClient jdbc;
    private final TeamService teams;

    public WorkflowService(JdbcClient jdbc, TeamService teams) {
        this.jdbc = jdbc;
        this.teams = teams;
    }

    public Workflow get(CurrentUser user, UUID id) {
        Workflow workflow = find(id).orElseThrow(() -> ApiException.notFound("Workflow"));
        UUID teamId = jdbc.sql("SELECT team_id FROM workflows WHERE id = :id").param("id", id).query(UUID.class).single();
        try {
            teams.requireRole(user, teamId, workflow.team(), TeamRole.VIEWER);
        } catch (ApiException e) {
            throw e.status().value() == 404 ? ApiException.notFound("Workflow") : e;
        }
        return workflow;
    }

    /** Unchecked read used by the status stream after access was verified once. */
    public Optional<Workflow> find(UUID id) {
        return jdbc.sql("""
                        SELECT w.id, w.type, w.status, t.slug, w.project_id, p.name AS project, w.environment_id, e.name AS environment,
                               w.attempts, w.last_error, w.created_at, w.updated_at,
                               j.id AS job_id, j.status AS job_status, j.requires_approval, ws.name AS workspace, j.plan_summary, j.error
                        FROM workflows w
                        JOIN teams t ON t.id = w.team_id
                        JOIN projects p ON p.id = w.project_id
                        LEFT JOIN environments e ON e.id = w.environment_id
                        LEFT JOIN provisioning_jobs j ON j.workflow_id = w.id
                        LEFT JOIN terraform_workspaces ws ON ws.id = j.workspace_id
                        WHERE w.id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> new Workflow(rs.getObject("id", UUID.class), rs.getString("type"), rs.getString("status"),
                        rs.getString("slug"), rs.getObject("project_id", UUID.class), rs.getString("project"),
                        rs.getObject("environment_id", UUID.class), rs.getString("environment"),
                        rs.getObject("job_id") == null ? null : new Job(rs.getObject("job_id", UUID.class), rs.getString("job_status"),
                                rs.getBoolean("requires_approval"), rs.getString("workspace"), rs.getString("plan_summary"), rs.getString("error")),
                        rs.getInt("attempts"), rs.getString("last_error"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class)))
                .optional();
    }
}
