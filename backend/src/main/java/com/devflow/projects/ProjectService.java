package com.devflow.projects;

import com.devflow.audit.AuditLog;
import com.devflow.catalog.Catalog;
import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import com.devflow.teams.TeamRole;
import com.devflow.teams.TeamService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProjectService {

    public record EnvironmentSummary(UUID id, String name, String status, String cloud, String region) {
    }

    public record Project(UUID id, String team, String name, String runtime, String database,
                          OffsetDateTime createdAt, List<EnvironmentSummary> environments) {
    }

    /** A project the caller may act on, with their role in its team. */
    public record ProjectRef(UUID id, String name, UUID teamId, String teamSlug, TeamRole role) {
    }

    private final JdbcClient jdbc;
    private final TeamService teams;
    private final Catalog catalog;
    private final AuditLog audit;

    public ProjectService(JdbcClient jdbc, TeamService teams, Catalog catalog, AuditLog audit) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.catalog = catalog;
        this.audit = audit;
    }

    @Transactional
    public Project register(CurrentUser user, String teamSlug, String name, String runtime, String database) {
        catalog.requireRuntime(runtime);
        catalog.requireDatabase(database);
        TeamService.TeamAccess access = teams.requireRole(user, teamSlug, TeamRole.DEVELOPER);
        // Row lock on the team serialises registrations, so concurrent requests cannot overshoot the quota
        teams.lockTeam(access.teamId());
        int quota = jdbc.sql("SELECT project_quota FROM teams WHERE id = :id").param("id", access.teamId()).query(Integer.class).single();
        int used = jdbc.sql("SELECT count(*) FROM projects WHERE team_id = :id").param("id", access.teamId()).query(Integer.class).single();
        if (used >= quota) {
            throw ApiException.rejected("Project quota reached", "Team " + teamSlug + " has used all " + quota + " project slots",
                    Map.of("quota", quota, "used", used));
        }
        if (jdbc.sql("SELECT 1 FROM projects WHERE team_id = :team AND name = :name")
                .param("team", access.teamId()).param("name", name).query(Integer.class).optional().isPresent()) {
            throw ApiException.conflict("Project already exists", "Team " + teamSlug + " already has a project named " + name);
        }
        UUID id = jdbc.sql("""
                        INSERT INTO projects (team_id, name, runtime, database_engine, created_by)
                        VALUES (:team, :name, :runtime, :db, :by) RETURNING id
                        """)
                .param("team", access.teamId()).param("name", name).param("runtime", runtime)
                .param("db", database).param("by", user.id())
                .query(UUID.class).single();
        audit.record(user.id(), access.teamId(), "PROJECT_REGISTERED", "project", id,
                Map.of("name", name, "runtime", runtime, "database", database));
        return load(id);
    }

    public List<Project> list(CurrentUser user, String teamSlug, String runtime) {
        List<UUID> ids = jdbc.sql("""
                        SELECT p.id FROM projects p
                        JOIN teams t ON t.id = p.team_id
                        LEFT JOIN team_members m ON m.team_id = p.team_id AND m.user_id = :user
                        WHERE (m.user_id IS NOT NULL OR :admin)
                          AND (CAST(:team AS text) IS NULL OR t.slug = :team)
                          AND (CAST(:runtime AS text) IS NULL OR p.runtime = :runtime)
                        ORDER BY t.slug, p.name
                        """)
                .param("user", user.id()).param("admin", user.platformAdmin())
                .param("team", teamSlug).param("runtime", runtime)
                .query(UUID.class).list();
        return ids.stream().map(this::load).toList();
    }

    public Project get(CurrentUser user, UUID id) {
        requireAccess(user, id, TeamRole.VIEWER);
        return load(id);
    }

    public ProjectRef requireAccess(CurrentUser user, UUID projectId, TeamRole minimum) {
        record Row(UUID teamId, String slug, String name) {
        }
        Row row = jdbc.sql("SELECT p.team_id, t.slug, p.name FROM projects p JOIN teams t ON t.id = p.team_id WHERE p.id = :id")
                .param("id", projectId)
                .query((rs, n) -> new Row(rs.getObject("team_id", UUID.class), rs.getString("slug"), rs.getString("name")))
                .optional().orElseThrow(() -> ApiException.notFound("Project"));
        TeamService.TeamAccess access;
        try {
            access = teams.requireRole(user, row.teamId(), row.slug(), minimum);
        } catch (ApiException e) {
            // Outsiders must not learn that the project exists
            throw e.status().value() == 404 ? ApiException.notFound("Project") : e;
        }
        return new ProjectRef(projectId, row.name(), row.teamId(), row.slug(), access.role());
    }

    private Project load(UUID id) {
        List<EnvironmentSummary> envs = jdbc.sql("""
                        SELECT id, name, status, cloud, region FROM environments WHERE project_id = :id
                        ORDER BY array_position(ARRAY['development','staging','production'], name)
                        """)
                .param("id", id)
                .query((rs, n) -> new EnvironmentSummary(rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getString("status"), rs.getString("cloud"), rs.getString("region")))
                .list();
        return jdbc.sql("""
                        SELECT p.id, t.slug, p.name, p.runtime, p.database_engine, p.created_at
                        FROM projects p JOIN teams t ON t.id = p.team_id WHERE p.id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> new Project(rs.getObject("id", UUID.class), rs.getString("slug"), rs.getString("name"),
                        rs.getString("runtime"), rs.getString("database_engine"), rs.getObject("created_at", OffsetDateTime.class), envs))
                .single();
    }
}
