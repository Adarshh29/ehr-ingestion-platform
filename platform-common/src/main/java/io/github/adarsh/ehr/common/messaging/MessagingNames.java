package io.github.adarsh.ehr.common.messaging;

public final class MessagingNames {
    public static final String EXCHANGE = "ehr.events";
    public static final String DEAD_EXCHANGE = "ehr.dead";
    public static final String REQUEST_QUEUE = "ehr.normalization.v1";
    public static final String RESULT_QUEUE = "ehr.completions.v1";
    public static final String REQUEST_KEY = "ingestion.requested.v1";
    public static final String RESULT_KEY = "normalization.completed.v1";
    private MessagingNames() {}
}
