package io.github.adarsh.ehr.intake.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record SubmissionRequest(
        @NotBlank @Pattern(regexp = "FHIR_JSON|HL7_V2") String format,
        @NotBlank @Size(max = 131072) String payload) {
}
