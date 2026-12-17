package com.devflow.projects;

import com.devflow.identity.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProjectController {

    public record RegisterProjectRequest(
            @NotBlank @Pattern(regexp = "^[a-z][a-z0-9-]{1,38}[a-z0-9]$", message = "must be 3-40 lowercase letters, digits or hyphens") String name,
            @NotBlank String runtime,
            String database) {
    }

    private final ProjectService projects;

    public ProjectController(ProjectService projects) {
        this.projects = projects;
    }

    // Registration is quick and synchronous; infrastructure is requested per environment and runs asynchronously
    @PostMapping("/api/v1/teams/{slug}/projects")
    public ResponseEntity<ProjectService.Project> register(CurrentUser user, @PathVariable String slug,
                                                           @Valid @RequestBody RegisterProjectRequest request) {
        String database = request.database() == null ? "none" : request.database();
        ProjectService.Project project = projects.register(user, slug, request.name(), request.runtime(), database);
        return ResponseEntity.created(URI.create("/api/v1/projects/" + project.id())).body(project);
    }

    @GetMapping("/api/v1/projects")
    public List<ProjectService.Project> list(CurrentUser user, @RequestParam(required = false) String team,
                                             @RequestParam(required = false) String runtime) {
        return projects.list(user, team, runtime);
    }

    @GetMapping("/api/v1/projects/{id}")
    public ProjectService.Project get(CurrentUser user, @PathVariable UUID id) {
        return projects.get(user, id);
    }
}
