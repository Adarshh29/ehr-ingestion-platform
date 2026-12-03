package io.github.adarsh.ehr.intake.domain;

import io.github.adarsh.ehr.intake.api.JobResponse;

record StoredJob(String clientId, String fingerprint, JobResponse response) { }
