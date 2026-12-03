package io.github.adarsh.ehr.normalization.web;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.adarsh.ehr.common.contract.NormalizedPatient;
import io.github.adarsh.ehr.common.web.ApiSecurityConfiguration;
import io.github.adarsh.ehr.normalization.service.NormalizationService;
import io.github.adarsh.ehr.normalization.service.ResultNotFoundException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = ResultController.class, properties = "ehr.api-keys=demo-client:local-demo-key,other-client:local-other-key")
@Import(ApiSecurityConfiguration.class)
@ContextConfiguration(classes = {ResultController.class, ApiExceptionHandler.class, ApiSecurityConfiguration.class})
class ResultControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean NormalizationService service;

    @Test
    void requiresAuthentication() throws Exception {
        mvc.perform(get("/v1/results/" + UUID.randomUUID())).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void derivesIdentityFromApiKeyAndIgnoresSpoofedClientHeader() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.result(id, "demo-client")).thenReturn(new ResultResponse(id, "SUCCEEDED", 1, null, null,
                Instant.parse("2026-12-03T00:00:00Z"), "test-correlation",
                List.of(new NormalizedPatient("synthetic-1", "Alex", "Example", null, "unknown"))));
        mvc.perform(get("/v1/results/" + id).header("X-API-Key", "local-demo-key").header("X-Client-ID", "other-client"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.recordCount").value(1))
                .andExpect(jsonPath("$.records[0].sourceId").value("synthetic-1"));
        verify(service).result(id, "demo-client");
    }

    @Test
    void ownerMismatchAndMissingResultShare404() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.result(id, "other-client")).thenThrow(new ResultNotFoundException());
        mvc.perform(get("/v1/results/" + id).header("X-API-Key", "local-other-key"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESULT_NOT_FOUND"));
    }

    @Test
    void invalidUuidHasSafeProblemResponse() throws Exception {
        mvc.perform(get("/v1/results/not-a-uuid").header("X-API-Key", "local-demo-key"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JOB_ID"));
    }

    @Test
    void internalFailureDoesNotLeakDatabaseDetails() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.result(id, "demo-client")).thenThrow(new IllegalStateException("jdbc-secret-password"));
        mvc.perform(get("/v1/results/" + id).header("X-API-Key", "local-demo-key"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("The result could not be retrieved."));
    }
}
