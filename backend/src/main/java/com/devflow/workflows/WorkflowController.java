package com.devflow.workflows;

import com.devflow.identity.CurrentUser;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class WorkflowController {

    private final WorkflowService workflows;
    private final Duration streamTimeout;
    private final Duration pollInterval;

    public WorkflowController(WorkflowService workflows,
                              @Value("${devflow.workflows.stream-timeout:PT5M}") Duration streamTimeout,
                              @Value("${devflow.workflows.stream-poll-interval:PT1S}") Duration pollInterval) {
        this.workflows = workflows;
        this.streamTimeout = streamTimeout;
        this.pollInterval = pollInterval;
    }

    @GetMapping("/api/v1/workflows/{id}")
    public WorkflowService.Workflow get(CurrentUser user, @PathVariable UUID id) {
        return workflows.get(user, id);
    }

    // Server-Sent Events: pushes each status change and closes once the workflow reaches a terminal state
    @GetMapping(path = "/api/v1/workflows/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(CurrentUser user, @PathVariable UUID id) {
        WorkflowService.Workflow first = workflows.get(user, id);
        SseEmitter emitter = new SseEmitter(streamTimeout.toMillis() + 5_000);
        Thread.ofVirtual().name("workflow-stream-" + id).start(() -> stream(emitter, first));
        return emitter;
    }

    private void stream(SseEmitter emitter, WorkflowService.Workflow first) {
        Instant deadline = Instant.now().plus(streamTimeout);
        WorkflowService.Workflow current = first;
        String lastSent = null;
        try {
            while (true) {
                String fingerprint = current.status() + "|" + (current.provisioningJob() == null ? "" : current.provisioningJob().status());
                if (!Objects.equals(fingerprint, lastSent)) {
                    emitter.send(SseEmitter.event().name("status").id(current.updatedAt().toString()).data(current, MediaType.APPLICATION_JSON));
                    lastSent = fingerprint;
                }
                if (WorkflowService.TERMINAL.contains(current.status()) || Instant.now().isAfter(deadline)) {
                    emitter.complete();
                    return;
                }
                Thread.sleep(pollInterval);
                current = workflows.find(first.id()).orElseThrow();
            }
        } catch (IOException | IllegalStateException e) {
            emitter.completeWithError(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        }
    }
}
