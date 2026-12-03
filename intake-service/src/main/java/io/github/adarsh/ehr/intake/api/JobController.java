package io.github.adarsh.ehr.intake.api;

import io.github.adarsh.ehr.common.web.ApiIdentityFilter;
import io.github.adarsh.ehr.intake.domain.IntakeService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/v1/ingestion-jobs")
public class JobController {
    private final IntakeService service;

    public JobController(IntakeService service) {
        this.service = service;
    }

    @PostMapping(consumes = "application/json")
    public ResponseEntity<JobResponse> submit(@RequestHeader("Idempotency-Key") String key,
                                               @Valid @RequestBody SubmissionRequest request,
                                               HttpServletRequest http) {
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new IllegalArgumentException("Idempotency-Key must contain 1 to 128 letters, digits, dots, underscores, colons or hyphens.");
        }
        JobResponse job = service.submit(client(http), key, (String) http.getAttribute(ApiIdentityFilter.CORRELATION_ID), request);
        return ResponseEntity.accepted().location(URI.create("/v1/ingestion-jobs/" + job.jobId())).body(job);
    }

    @GetMapping("/{jobId}")
    public JobResponse status(@PathVariable UUID jobId, HttpServletRequest http) {
        return service.status(client(http), jobId);
    }

    private static String client(HttpServletRequest http) {
        String client = (String) http.getAttribute(ApiIdentityFilter.CLIENT_ID);
        if (client == null) throw new IllegalStateException("Authenticated identity missing");
        return client;
    }
}
