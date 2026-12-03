package io.github.adarsh.ehr.common.contract;

public record NormalizedPatient(String sourceId, String givenName, String familyName,
        String birthDate, String gender) {}
