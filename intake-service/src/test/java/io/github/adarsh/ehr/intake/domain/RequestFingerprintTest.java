package io.github.adarsh.ehr.intake.domain;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RequestFingerprintTest {
    @Test
    void fingerprintsExactFormatAndPayloadDeterministically() {
        assertThat(RequestFingerprint.of("FHIR_JSON", "{\"a\":1}"))
                .hasSize(64).isEqualTo(RequestFingerprint.of("FHIR_JSON", "{\"a\":1}"))
                .isNotEqualTo(RequestFingerprint.of("FHIR_JSON", "{ \"a\":1}"))
                .isNotEqualTo(RequestFingerprint.of("HL7_V2", "{\"a\":1}"));
    }
}
