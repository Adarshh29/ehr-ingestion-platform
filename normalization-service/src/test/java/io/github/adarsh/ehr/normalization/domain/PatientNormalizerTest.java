package io.github.adarsh.ehr.normalization.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.adarsh.ehr.common.contract.NormalizedPatient;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class PatientNormalizerTest {
    private final PatientNormalizer normalizer = new PatientNormalizer(new ObjectMapper());
    private static final String PATIENT = """
            {"resourceType":"Patient","id":"synthetic-1","name":[{"family":"Example","given":["Alex"]}],
             "birthDate":"2000-02-29","gender":"other"}
            """;
    private static final String HL7 = "MSH|^~\\&|DEMO|LOCAL|EHR|LOCAL|20261203120000||ADT^A01|test-1|P|2.5\r"
            + "PID|1||synthetic-1^^^DEMO||Example^Alex||20000229|O\r";

    @Test
    void normalizesSyntheticPatientDeterministically() {
        List<NormalizedPatient> first = normalizer.normalize("FHIR_JSON", PATIENT);
        assertThat(first).containsExactly(new NormalizedPatient("synthetic-1", "Alex", "Example", "2000-02-29", "other"));
        assertThat(normalizer.normalize("FHIR_JSON", PATIENT)).isEqualTo(first);
    }

    @Test
    void acceptsOptionalBirthDateAndGenderAndUsesFirstName() {
        var result = normalizer.normalize("FHIR_JSON", """
                {"resourceType":"Patient","id":"p-1","name":[{"family":"Example"},{"family":"Unused"}]}
                """);
        assertThat(result).containsExactly(new NormalizedPatient("p-1", "", "Example", null, "unknown"));
    }

    @Test
    void normalizesCollectionBundleInInputOrder() {
        String payload = "{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[{\"resource\":" + PATIENT
                + "},{\"resource\":" + PATIENT.replace("synthetic-1", "synthetic-2") + "}]}";
        assertThat(normalizer.normalize("FHIR_JSON", payload)).extracting(NormalizedPatient::sourceId)
                .containsExactly("synthetic-1", "synthetic-2");
    }

    @Test
    void rejectsDuplicateIdsWithinBundle() {
        String payload = "{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[{\"resource\":" + PATIENT
                + "},{\"resource\":" + PATIENT + "}]}";
        assertCode("FHIR_JSON", payload, "DUPLICATE_PATIENT");
    }

    @Test
    void rejectsBundleOverRecordLimitBeforeProcessing() {
        String entries = String.join(",", java.util.Collections.nCopies(101, "{\"resource\":" + PATIENT + "}"));
        assertCode("FHIR_JSON", "{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[" + entries + "]}", "INVALID_BUNDLE");
    }

    @Test
    void rejectsAnEntireBundleWhenLaterPatientIsInvalid() {
        String payload = "{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[{\"resource\":" + PATIENT
                + "},{\"resource\":{\"resourceType\":\"Patient\",\"id\":\"missing-name\"}}]}";
        assertThatThrownBy(() -> normalizer.normalize("FHIR_JSON", payload)).isInstanceOf(InvalidPayloadException.class);
    }

    @ParameterizedTest
    @MethodSource("invalidFhir")
    void rejectsInvalidFhirWithSafeMessage(String payload, String code) {
        assertCode("FHIR_JSON", payload, code);
    }

    static Stream<Arguments> invalidFhir() {
        return Stream.of(
                Arguments.of("not-json-secret-content", "INVALID_JSON"),
                Arguments.of(PATIENT + "{}", "INVALID_JSON"),
                Arguments.of(PATIENT.replace("\"id\":\"synthetic-1\"", "\"id\":\"synthetic-1\",\"id\":\"ambiguous\""), "INVALID_JSON"),
                Arguments.of("[]", "INVALID_FHIR"),
                Arguments.of(PATIENT.replace("2000-02-29", "2001-02-29"), "INVALID_PATIENT"),
                Arguments.of(PATIENT.replace("2000-02-29", "2000"), "INVALID_PATIENT"),
                Arguments.of(PATIENT.replace("\"other\"", "\"invalid\""), "INVALID_PATIENT"),
                Arguments.of(PATIENT.replace("synthetic-1", "bad id"), "INVALID_PATIENT"),
                Arguments.of(PATIENT.replace("\"Example\"", "42"), "INVALID_PATIENT"),
                Arguments.of("{\"resourceType\":\"Observation\"}", "UNSUPPORTED_FHIR_RESOURCE"),
                Arguments.of("{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[]}", "INVALID_BUNDLE"),
                Arguments.of("{\"resourceType\":\"Bundle\",\"type\":\"transaction\",\"entry\":[]}", "UNSUPPORTED_FHIR_RESOURCE"),
                Arguments.of("{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[{\"fullUrl\":\"https://example.invalid/patient\"}]}", "INVALID_BUNDLE"));
    }

    @Test
    void hl7AndFhirProduceSameCanonicalPatient() {
        assertThat(normalizer.normalize("HL7_V2", HL7)).isEqualTo(normalizer.normalize("FHIR_JSON", PATIENT));
        assertThat(normalizer.normalize("HL7_V2", HL7.replace("\r", "\n")))
                .isEqualTo(normalizer.normalize("FHIR_JSON", PATIENT));
    }

    @ParameterizedTest
    @MethodSource("invalidHl7")
    void rejectsUnsupportedOrMalformedHl7(String payload, String code) {
        assertCode("HL7_V2", payload, code);
    }

    static Stream<Arguments> invalidHl7() {
        return Stream.of(
                Arguments.of(HL7.replace("MSH|", "MSH*"), "UNSUPPORTED_HL7"),
                Arguments.of(HL7.replace("ADT^A01", "ORM^O01"), "UNSUPPORTED_HL7"),
                Arguments.of(HL7.replace("ADT^A01", "ADT^A03"), "UNSUPPORTED_HL7"),
                Arguments.of(HL7.replace("|2.5", "|3.0"), "UNSUPPORTED_HL7"),
                Arguments.of(HL7.replace("20000229", "20010229"), "INVALID_HL7"),
                Arguments.of(HL7.replace("20000229", "20000229120000"), "INVALID_HL7"),
                Arguments.of(HL7.replace("synthetic-1^^^DEMO", ""), "INVALID_HL7"),
                Arguments.of(HL7.replace("Example^Alex", "Example^Alex~Other^Name"), "UNSUPPORTED_HL7"),
                Arguments.of(HL7.replace("|O\r", "|X\r"), "INVALID_HL7"),
                Arguments.of(HL7 + "PID|1||duplicate||Example^Alex||20000229|O", "INVALID_HL7"),
                Arguments.of(HL7 + HL7, "INVALID_HL7"));
    }

    @Test
    void rejectsUnknownFormatsAndOversizedUtf8Payloads() {
        assertCode("CSV", PATIENT, "UNSUPPORTED_FORMAT");
        assertCode("FHIR_JSON", "é".repeat(70_000), "INVALID_PAYLOAD");
        assertCode("FHIR_JSON", " ", "INVALID_PAYLOAD");
    }

    private void assertCode(String format, String payload, String code) {
        assertThatThrownBy(() -> normalizer.normalize(format, payload))
                .isInstanceOfSatisfying(InvalidPayloadException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(code);
                    assertThat(ex.getMessage()).doesNotContain("secret-content", "https://example.invalid");
                });
    }
}
