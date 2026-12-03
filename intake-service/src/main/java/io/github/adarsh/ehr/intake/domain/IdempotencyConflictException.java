package io.github.adarsh.ehr.intake.domain;

public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException() {
        super("Idempotency key has already been used with different request content.");
    }
}
