package io.github.adarsh.ehr.normalization.service;

/** Conflicting event/job identity is a protocol error, never a second processing attempt. */
public class ConflictingRequestException extends RuntimeException {
    public ConflictingRequestException() {
        super("Request identity was reused with different content.");
    }
}
