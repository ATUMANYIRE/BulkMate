package com.bulkmate.common.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The single error body shape returned by every failing request. */
public record ApiError(Instant timestamp, int status, String code, String message, String path, String requestId,
                       List<FieldViolation> violations, Map<String, Object> details) {
    public record FieldViolation(String field, String message) {}
}
