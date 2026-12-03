package io.github.adarsh.ehr.intake.api;

import io.github.adarsh.ehr.common.web.ApiSecurityConfiguration;
import io.github.adarsh.ehr.intake.domain.IdempotencyConflictException;
import io.github.adarsh.ehr.intake.domain.IntakeService;
import io.github.adarsh.ehr.intake.domain.JobNotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest
@ContextConfiguration(classes = {JobController.class, ApiExceptionHandler.class, ApiSecurityConfiguration.class})
@TestPropertySource(properties = {"ehr.api-keys=alice:alice-test-api-key,bob:bob-test-api-key", "ehr.max-request-bytes=1024",
        "spring.jackson.deserialization.fail-on-unknown-properties=true"})
class JobControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean IntakeService service;
    private static final UUID ID = UUID.fromString("913e0500-0fe9-4db3-aa18-fc9ab963449e");
    private static final String JSON = "{\"format\":\"FHIR_JSON\",\"payload\":\"{}\"}";

    @Test
    void acceptsSubmissionAndUsesAuthenticatedOwnerInsteadOfSpoofedHeader() throws Exception {
        when(service.submit(eq("alice"), eq("key-1"), anyString(), any()))
                .thenReturn(new JobResponse(ID, "QUEUED", Instant.parse("2026-01-01T00:00:00Z"), "corr-1", null, null, null, null));
        mvc.perform(post("/v1/ingestion-jobs").header("X-API-Key", "alice-test-api-key")
                        .header("X-Client-ID", "bob").header("X-Correlation-ID", "corr-1")
                        .header("Idempotency-Key", "key-1").contentType("application/json").content(JSON))
                .andExpect(status().isAccepted()).andExpect(header().string("Location", "/v1/ingestion-jobs/" + ID))
                .andExpect(jsonPath("$.jobId").value(ID.toString())).andExpect(jsonPath("$.status").value("QUEUED"));
        verify(service).submit(eq("alice"), eq("key-1"), anyString(), any());
    }

    @Test
    void requiresAuthentication() throws Exception {
        mvc.perform(post("/v1/ingestion-jobs").header("Idempotency-Key", "key-1").contentType("application/json").content(JSON))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void rejectsInvalidKey() throws Exception {
        mvc.perform(post("/v1/ingestion-jobs").header("X-API-Key", "alice-test-api-key").header("Idempotency-Key", "bad key")
                        .contentType("application/json").content(JSON))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        verifyNoInteractions(service);
    }

    @Test
    void requiresIdempotencyHeader() throws Exception {
        mvc.perform(post("/v1/ingestion-jobs").header("X-API-Key", "alice-test-api-key").contentType("application/json").content(JSON))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void rejectsUnsupportedFormatsAndEmptyPayloads() throws Exception {
        for (String json : new String[]{"{\"format\":\"CSV\",\"payload\":\"x\"}", "{\"format\":\"FHIR_JSON\",\"payload\":\" \"}"}) {
            mvc.perform(post("/v1/ingestion-jobs").header("X-API-Key", "alice-test-api-key").header("Idempotency-Key", "key-1")
                            .contentType("application/json").content(json)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
    }

    @Test
    void rejectsOversizedActualBody() throws Exception {
        mvc.perform(post("/v1/ingestion-jobs").header("X-API-Key", "alice-test-api-key").header("Idempotency-Key", "key-1")
                        .contentType("application/json").content("{\"format\":\"FHIR_JSON\",\"payload\":\"" + "a".repeat(1100) + "\"}"))
                .andExpect(status().isPayloadTooLarge());
        verifyNoInteractions(service);
    }

    @Test
    void reportsConflictingRetries() throws Exception {
        when(service.submit(anyString(), anyString(), anyString(), any())).thenThrow(new IdempotencyConflictException());
        mvc.perform(post("/v1/ingestion-jobs").header("X-API-Key", "alice-test-api-key").header("Idempotency-Key", "key-1")
                        .contentType("application/json").content(JSON)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void statusIsScopedToAuthenticatedOwner() throws Exception {
        when(service.status("bob", ID)).thenThrow(new JobNotFoundException());
        mvc.perform(get("/v1/ingestion-jobs/" + ID).header("X-API-Key", "bob-test-api-key").header("X-Client-ID", "alice"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
        verify(service).status("bob", ID);
    }
}
