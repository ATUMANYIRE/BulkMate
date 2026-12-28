package com.bulkmate.common.web;

import com.bulkmate.common.api.ApiError;
import com.bulkmate.common.config.BulkMateProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Rejects oversize bodies: by Content-Length up front, and by counting bytes for chunked uploads. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class RequestSizeLimitFilter extends OncePerRequestFilter {
    private final BulkMateProperties props;
    private final ObjectMapper mapper;

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        long max = props.security().maxRequestBytes();
        if (req.getContentLengthLong() > max) {
            reject(req, res);
            return;
        }
        try {
            chain.doFilter(new Limited(req, max), res);
        } catch (BodyTooLarge e) {
            if (!res.isCommitted()) reject(req, res);
        }
    }

    private void reject(HttpServletRequest req, HttpServletResponse res) throws IOException {
        res.setStatus(413);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        mapper.writeValue(res.getOutputStream(), new ApiError(Instant.now(), 413, "PAYLOAD_TOO_LARGE",
                "Request body too large", req.getRequestURI(), MDC.get("requestId"), null, null));
    }

    static class BodyTooLarge extends RuntimeException {
        BodyTooLarge() {
            super("body too large", null, false, false);
        }
    }

    private static class Limited extends HttpServletRequestWrapper {
        private final long max;

        Limited(HttpServletRequest r, long max) {
            super(r);
            this.max = max;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            ServletInputStream in = super.getInputStream();
            return new ServletInputStream() {
                long count;

                @Override
                public int read() throws IOException {
                    int b = in.read();
                    if (b >= 0 && ++count > max) throw new BodyTooLarge();
                    return b;
                }

                @Override
                public int read(byte[] buf, int off, int len) throws IOException {
                    int n = in.read(buf, off, len);
                    if (n > 0 && (count += n) > max) throw new BodyTooLarge();
                    return n;
                }

                @Override
                public boolean isFinished() {
                    return in.isFinished();
                }

                @Override
                public boolean isReady() {
                    return in.isReady();
                }

                @Override
                public void setReadListener(ReadListener l) {
                    in.setReadListener(l);
                }
            };
        }
    }
}
