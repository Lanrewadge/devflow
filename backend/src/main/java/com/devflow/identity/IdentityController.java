package com.devflow.identity;

import com.devflow.teams.TeamService;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class IdentityController {

    public record Me(CurrentUser user, List<TeamService.Team> teams) {
    }

    private final TeamService teams;

    public IdentityController(TeamService teams) {
        this.teams = teams;
    }

    @GetMapping("/api/v1/me")
    public Me me(CurrentUser user) {
        return new Me(user, teams.listFor(user));
    }
}
