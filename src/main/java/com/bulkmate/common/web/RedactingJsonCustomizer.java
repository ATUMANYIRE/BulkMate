package com.bulkmate.common.web;

import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/** Same masking as {@link RedactingConverter}, applied to every string in a structured (JSON) log line: message, stack trace and MDC values. */
public class RedactingJsonCustomizer implements StructuredLoggingJsonMembersCustomizer<Object> {
    @Override
    public void customize(JsonWriter.Members<Object> members) {
        members.applyingValueProcessor(JsonWriter.ValueProcessor.of(String.class, RedactingConverter::redact));
    }
}
