package io.github.adarsh.ehr.normalization.service;

public class ResultNotFoundException extends RuntimeException {
    public ResultNotFoundException() {
        super("No result was found for this job.");
    }
}
