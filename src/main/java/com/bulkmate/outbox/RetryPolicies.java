package com.bulkmate.outbox;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.config.BulkMateProperties.Policy;
import java.time.Duration;
import java.util.function.DoubleSupplier;
import org.springframework.stereotype.Component;

/** Exponential backoff with jitter, bounded by a maximum delay and a maximum number of attempts. */
@Component
public class RetryPolicies {
    private final BulkMateProperties props;
    private final DoubleSupplier random;

    @org.springframework.beans.factory.annotation.Autowired
    public RetryPolicies(BulkMateProperties props) {
        this(props, Math::random);
    }

    RetryPolicies(BulkMateProperties props, DoubleSupplier random) {
        this.props = props;
        this.random = random;
    }

    public Policy policyFor(String type) {
        return props.outbox().policyFor(type);
    }

    public boolean exhausted(String type, int attemptsSoFar) {
        return attemptsSoFar >= policyFor(type).maxAttempts();
    }

    /** Delay before attempt {@code attemptsSoFar + 1}: base * 2^(attemptsSoFar-1), capped, then +/- jitter. Never negative, never above max*(1+jitter). */
    public Duration delayAfter(String type, int attemptsSoFar) {
        Policy p = policyFor(type);
        long exp = Math.min(Math.max(attemptsSoFar - 1, 0), 30);
        double ms = (double) p.baseDelay().toMillis() * Math.pow(2, exp);
        ms = Math.min(ms, p.maxDelay().toMillis());
        double jitter = Math.max(0, Math.min(1, p.jitter()));
        ms *= 1 + jitter * (2 * random.getAsDouble() - 1);
        return Duration.ofMillis(Math.max(0, Math.round(ms)));
    }
}
