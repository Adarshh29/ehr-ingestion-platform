package io.github.adarsh.ehr.normalization.domain;

/** A deterministic domain rejection, safe to expose without echoing the source payload. */
public class InvalidPayloadException extends RuntimeException {
    private final String code;

    public InvalidPayloadException(String code, String safeMessage) {
        super(safeMessage);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
