package com.devflow.teams;

import com.devflow.audit.AuditLog;
import com.devflow.identity.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1/teams")
public class TeamController {

    public record CreateTeamRequest(
            @NotBlank @Pattern(regexp = "^[a-z][a-z0-9-]{1,38}[a-z0-9]$", message = "must be 3-40 lowercase letters, digits or hyphens") String slug,
            @NotBlank @Size(max = 100) String name) {
    }

    public record MemberRequest(@NotNull TeamRole role) {
    }

    public record UpdateTeamRequest(@NotNull @Min(1) @Max(1000) Integer projectQuota) {
    }

    public record AuditPage(List<AuditLog.Entry> items, Long nextCursor) {
    }

    private final TeamService teams;
    private final AuditLog audit;

    public TeamController(TeamService teams, AuditLog audit) {
        this.teams = teams;
        this.audit = audit;
    }

    @PostMapping
    public ResponseEntity<TeamService.Team> create(CurrentUser user, @Valid @RequestBody CreateTeamRequest request) {
        TeamService.Team team = teams.create(user, request.slug(), request.name().trim());
        return ResponseEntity.created(URI.create("/api/v1/teams/" + team.slug())).body(team);
    }

    @GetMapping
    public List<TeamService.Team> list(CurrentUser user) {
        return teams.listFor(user);
    }

    @GetMapping("/{slug}")
    public TeamService.TeamDetail get(CurrentUser user, @PathVariable String slug) {
        return teams.get(user, slug);
    }

    @PatchMapping("/{slug}")
    public TeamService.Team update(CurrentUser user, @PathVariable String slug, @Valid @RequestBody UpdateTeamRequest request) {
        return teams.setQuota(user, slug, request.projectQuota());
    }

    // PUT is an idempotent upsert: adding a member twice, or re-sending the same role, changes nothing
    @PutMapping("/{slug}/members/{email}")
    public TeamService.Member putMember(CurrentUser user, @PathVariable String slug, @PathVariable @Email String email,
                                        @Valid @RequestBody MemberRequest request) {
        return teams.upsertMember(user, slug, email, request.role());
    }

    @DeleteMapping("/{slug}/members/{email}")
    public ResponseEntity<Void> removeMember(CurrentUser user, @PathVariable String slug, @PathVariable @Email String email) {
        teams.removeMember(user, slug, email);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{slug}/audit-logs")
    public AuditPage auditLogs(CurrentUser user, @PathVariable String slug,
                               @RequestParam(required = false) Long before,
                               @RequestParam(defaultValue = "50") int limit) {
        TeamService.TeamAccess access = teams.requireRole(user, slug, TeamRole.MAINTAINER);
        List<AuditLog.Entry> items = audit.forTeam(access.teamId(), before, limit);
        Long next = items.size() == Math.clamp(limit, 1, 200) ? items.getLast().id() : null;
        return new AuditPage(items, next);
    }
}
