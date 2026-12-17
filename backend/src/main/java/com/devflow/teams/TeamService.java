package com.devflow.teams;

import com.devflow.audit.AuditLog;
import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import com.devflow.identity.UserService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TeamService {

    public record Team(UUID id, String slug, String name, int projectQuota, TeamRole myRole) {
    }

    public record Member(UUID userId, String email, String displayName, TeamRole role, OffsetDateTime addedAt) {
    }

    public record TeamDetail(Team team, List<Member> members) {
    }

    /** The caller's resolved access to one team; platform admins act as OWNER. */
    public record TeamAccess(UUID teamId, String slug, TeamRole role) {
    }

    private final JdbcClient jdbc;
    private final UserService users;
    private final AuditLog audit;
    private final int defaultQuota;

    public TeamService(JdbcClient jdbc, UserService users, AuditLog audit,
                       @Value("${devflow.teams.default-project-quota}") int defaultQuota) {
        this.jdbc = jdbc;
        this.users = users;
        this.audit = audit;
        this.defaultQuota = defaultQuota;
    }

    @Transactional
    public Team create(CurrentUser user, String slug, String name) {
        UUID id = jdbc.sql("INSERT INTO teams (slug, name, project_quota, created_by) VALUES (:slug, :name, :quota, :by) RETURNING id")
                .param("slug", slug).param("name", name).param("quota", defaultQuota).param("by", user.id())
                .query(UUID.class).single();
        jdbc.sql("INSERT INTO team_members (team_id, user_id, role) VALUES (:team, :user, 'OWNER')")
                .param("team", id).param("user", user.id()).update();
        audit.record(user.id(), id, "TEAM_CREATED", "team", id, Map.of("slug", slug));
        return new Team(id, slug, name, defaultQuota, TeamRole.OWNER);
    }

    public List<Team> listFor(CurrentUser user) {
        return jdbc.sql("""
                        SELECT t.id, t.slug, t.name, t.project_quota, m.role
                        FROM teams t LEFT JOIN team_members m ON m.team_id = t.id AND m.user_id = :user
                        WHERE m.user_id IS NOT NULL OR :admin
                        ORDER BY t.slug
                        """)
                .param("user", user.id()).param("admin", user.platformAdmin())
                .query((rs, n) -> new Team(rs.getObject("id", UUID.class), rs.getString("slug"), rs.getString("name"),
                        rs.getInt("project_quota"), rs.getString("role") == null ? null : TeamRole.valueOf(rs.getString("role"))))
                .list();
    }

    public TeamDetail get(CurrentUser user, String slug) {
        TeamAccess access = requireRole(user, slug, TeamRole.VIEWER);
        Team team = jdbc.sql("SELECT id, slug, name, project_quota FROM teams WHERE id = :id")
                .param("id", access.teamId())
                .query((rs, n) -> new Team(rs.getObject("id", UUID.class), rs.getString("slug"), rs.getString("name"),
                        rs.getInt("project_quota"), access.role()))
                .single();
        return new TeamDetail(team, members(access.teamId()));
    }

    @Transactional
    public Member upsertMember(CurrentUser user, String slug, String email, TeamRole role) {
        TeamAccess access = requireRole(user, slug, TeamRole.MAINTAINER);
        lockTeam(access.teamId());
        UUID target = users.findIdByEmail(email).orElseThrow(() -> ApiException.rejected("Unknown user",
                "The user must sign in to DevFlow once before they can be added to a team", Map.of("email", email)));
        TeamRole current = roleOf(access.teamId(), target);
        if ((role == TeamRole.OWNER || current == TeamRole.OWNER) && access.role() != TeamRole.OWNER) {
            throw ApiException.forbidden("Only a team owner can grant or change the OWNER role");
        }
        if (current == TeamRole.OWNER && role != TeamRole.OWNER && ownerCount(access.teamId()) == 1) {
            throw ApiException.conflict("Last owner", "A team must keep at least one owner");
        }
        jdbc.sql("""
                        INSERT INTO team_members (team_id, user_id, role) VALUES (:team, :user, :role)
                        ON CONFLICT (team_id, user_id) DO UPDATE SET role = EXCLUDED.role
                        """)
                .param("team", access.teamId()).param("user", target).param("role", role.name()).update();
        audit.record(user.id(), access.teamId(), current == null ? "MEMBER_ADDED" : "MEMBER_ROLE_CHANGED", "user", target,
                Map.of("email", email.toLowerCase(), "role", role.name(), "previousRole", String.valueOf(current)));
        return members(access.teamId()).stream().filter(m -> m.userId().equals(target)).findFirst().orElseThrow();
    }

    @Transactional
    public void removeMember(CurrentUser user, String slug, String email) {
        TeamAccess access = requireRole(user, slug, TeamRole.MAINTAINER);
        lockTeam(access.teamId());
        UUID memberId = users.findIdByEmail(email).orElseThrow(() -> ApiException.notFound("Team member"));
        TeamRole current = roleOf(access.teamId(), memberId);
        if (current == null) {
            throw ApiException.notFound("Team member");
        }
        if (current == TeamRole.OWNER) {
            if (access.role() != TeamRole.OWNER) {
                throw ApiException.forbidden("Only a team owner can remove an owner");
            }
            if (ownerCount(access.teamId()) == 1) {
                throw ApiException.conflict("Last owner", "A team must keep at least one owner");
            }
        }
        jdbc.sql("DELETE FROM team_members WHERE team_id = :team AND user_id = :user")
                .param("team", access.teamId()).param("user", memberId).update();
        audit.record(user.id(), access.teamId(), "MEMBER_REMOVED", "user", memberId, Map.of("email", email.toLowerCase(), "role", current.name()));
    }

    @Transactional
    public Team setQuota(CurrentUser user, String slug, int quota) {
        if (!user.platformAdmin()) {
            throw ApiException.forbidden("Only platform admins can change team quotas");
        }
        TeamAccess access = requireRole(user, slug, TeamRole.VIEWER);
        jdbc.sql("UPDATE teams SET project_quota = :quota WHERE id = :id").param("quota", quota).param("id", access.teamId()).update();
        audit.record(user.id(), access.teamId(), "TEAM_QUOTA_CHANGED", "team", access.teamId(), Map.of("projectQuota", quota));
        return get(user, slug).team();
    }

    /** Non-members get 404 rather than 403, so team names cannot be discovered by probing. */
    public TeamAccess requireRole(CurrentUser user, String slug, TeamRole minimum) {
        UUID teamId = jdbc.sql("SELECT id FROM teams WHERE slug = :slug").param("slug", slug).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Team"));
        return requireRole(user, teamId, slug, minimum);
    }

    public TeamAccess requireRole(CurrentUser user, UUID teamId, String slug, TeamRole minimum) {
        TeamRole role = user.platformAdmin() ? TeamRole.OWNER : roleOf(teamId, user.id());
        if (role == null) {
            throw ApiException.notFound("Team");
        }
        if (!role.atLeast(minimum)) {
            throw ApiException.forbidden("This action needs the " + minimum + " role or higher in team " + slug);
        }
        return new TeamAccess(teamId, slug, role);
    }

    public void lockTeam(UUID teamId) {
        jdbc.sql("SELECT id FROM teams WHERE id = :id FOR UPDATE").param("id", teamId).query(UUID.class).single();
    }

    private TeamRole roleOf(UUID teamId, UUID userId) {
        return jdbc.sql("SELECT role FROM team_members WHERE team_id = :team AND user_id = :user")
                .param("team", teamId).param("user", userId)
                .query(String.class).optional().map(TeamRole::valueOf).orElse(null);
    }

    private int ownerCount(UUID teamId) {
        return jdbc.sql("SELECT count(*) FROM team_members WHERE team_id = :team AND role = 'OWNER'")
                .param("team", teamId).query(Integer.class).single();
    }

    private List<Member> members(UUID teamId) {
        return jdbc.sql("""
                        SELECT u.id, u.email, u.display_name, m.role, m.added_at
                        FROM team_members m JOIN users u ON u.id = m.user_id
                        WHERE m.team_id = :team
                        ORDER BY m.added_at, u.email
                        """)
                .param("team", teamId)
                .query((rs, n) -> new Member(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("display_name"),
                        TeamRole.valueOf(rs.getString("role")), rs.getObject("added_at", OffsetDateTime.class)))
                .list();
    }
}
