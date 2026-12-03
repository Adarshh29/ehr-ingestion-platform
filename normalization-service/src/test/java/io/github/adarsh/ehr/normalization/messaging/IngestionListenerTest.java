package io.github.adarsh.ehr.normalization.messaging;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.adarsh.ehr.common.contract.IngestionRequested;
import io.github.adarsh.ehr.normalization.service.NormalizationService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IngestionListenerTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final NormalizationService service = mock(NormalizationService.class);
    private final IngestionListener listener = new IngestionListener(mapper, service);

    @Test
    void usesExplicitVersionedContract() throws Exception {
        IngestionRequested event = new IngestionRequested(1, UUID.randomUUID(), UUID.randomUUID(), "demo-client",
                "test-1", "FHIR_JSON", "{}", Instant.parse("2026-12-03T00:00:00Z"));
        listener.receive(mapper.writeValueAsString(event));
        verify(service).process(event);
    }

    @Test
    void malformedMessageHasSafeErrorWithoutJacksonCause() {
        assertThatThrownBy(() -> listener.receive("{secret-patient-data"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Malformed ingestion event envelope.")
                .hasNoCause();
        verifyNoInteractions(service);
    }
}
