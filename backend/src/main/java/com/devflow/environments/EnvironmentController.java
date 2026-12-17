package com.devflow.environments;

import com.devflow.identity.CurrentUser;
import com.devflow.provisioning.ProvisioningService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EnvironmentController {

    public record Resources(@NotBlank String cpu, @NotBlank String memory) {
    }

    public record RequestEnvironment(@NotBlank String environment, @NotBlank String cloud, @NotBlank String region,
                                     @NotNull @Valid Resources resources) {
    }

    private final ProvisioningService provisioning;
    private final EnvironmentService environments;

    public EnvironmentController(ProvisioningService provisioning, EnvironmentService environments) {
        this.provisioning = provisioning;
        this.environments = environments;
    }

    // Long-running: 202 Accepted with a workflow to poll or stream, never an HTTP request held open during Terraform
    @PostMapping("/api/v1/projects/{projectId}/environments")
    public ResponseEntity<ProvisioningService.Accepted> request(CurrentUser user, @PathVariable UUID projectId,
                                                                @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                                @Valid @RequestBody RequestEnvironment body) {
        ProvisioningService.Result result = provisioning.requestEnvironment(user, projectId, idempotencyKey,
                new ProvisioningService.EnvironmentRequest(body.environment(), body.cloud(), body.region(),
                        body.resources().cpu(), body.resources().memory()));
        URI workflow = URI.create("/api/v1/workflows/" + result.accepted().workflowId());
        if (result.created()) {
            return ResponseEntity.accepted().location(workflow).body(result.accepted());
        }
        return ResponseEntity.ok().location(workflow).header("Idempotent-Replayed", "true").body(result.accepted());
    }

    @GetMapping("/api/v1/environments/{id}")
    public EnvironmentService.Environment get(CurrentUser user, @PathVariable UUID id) {
        return environments.get(user, id);
    }
}
