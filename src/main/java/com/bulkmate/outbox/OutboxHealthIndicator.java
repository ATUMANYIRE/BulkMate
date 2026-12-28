package com.bulkmate.outbox;

import com.bulkmate.common.config.BulkMateProperties;
import java.util.Optional;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * UP while the poll loop is ticking (or the worker is deliberately off). Reports no queue contents or error text: a growing queue
 * is an alerting concern (see the outbox metrics), a stalled loop is a reason to restart the process.
 */
@Component("outbox")
public class OutboxHealthIndicator implements HealthIndicator {
    private final Optional<OutboxWorker> worker;
    private final BulkMateProperties props;

    public OutboxHealthIndicator(Optional<OutboxWorker> worker, BulkMateProperties props) {
        this.worker = worker;
        this.props = props;
    }

    @Override
    public Health health() {
        if (worker.isEmpty()) return Health.up().withDetail("worker", "disabled").build();
        OutboxWorker w = worker.get();
        if (!w.isRunning()) return Health.outOfService().withDetail("worker", "stopped").build();
        long limit = props.outbox().maxTickGap().toMillis() + props.outbox().pollInterval().toMillis();
        return w.millisSinceLastTick() > limit ? Health.down().withDetail("worker", "stalled").build() : Health.up().withDetail("worker", "running").build();
    }
}
