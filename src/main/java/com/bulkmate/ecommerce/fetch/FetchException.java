package com.bulkmate.ecommerce.fetch;

import com.bulkmate.common.api.ApiException;
import lombok.Getter;
import org.springframework.http.HttpStatus;

/** Failure while fetching a third-party page. Messages are safe to return to clients: no internal addresses or stack data. */
@Getter
public class FetchException extends ApiException {
    private final int upstreamStatus;

    public FetchException(HttpStatus status, String code, String message) {
        this(status, code, message, 0);
    }

    public FetchException(HttpStatus status, String code, String message, int upstreamStatus) {
        super(status, code, message);
        this.upstreamStatus = upstreamStatus;
    }

    public static FetchException invalidUrl(String why) {
        return new FetchException(HttpStatus.BAD_REQUEST, "INVALID_URL", why);
    }

    public static FetchException notAllowed(String why) {
        return new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "URL_NOT_ALLOWED", why);
    }
}
