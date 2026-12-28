package com.bulkmate.outbox;

import com.bulkmate.common.config.BulkMateProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Background polling loop with a fixed-size handler pool. Only as many events are claimed as there are free worker slots (backpressure),
 * so the number of threads and in-flight events is bounded. A handler that overruns {@code handler-timeout} is interrupted and retried.
 * On shutdown it stops claiming, lets running handlers finish for {@code shutdown-grace}, then interrupts; anything unfinished is
 * recovered by lease expiry on the next start.
 */
@Component
@ConditionalOnProperty(prefix = "bulkmate.outbox", name = "worker-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxWorker implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);
    private final OutboxProcessor processor;
    private final OutboxStore store;
    private final BulkMateProperties props;
    private final Clock clock;
    private final Map<UUID, Running> running = new ConcurrentHashMap<>();
    private final AtomicLong lastTickMillis = new AtomicLong();
    private final AtomicInteger ticks = new AtomicInteger();
    private volatile boolean active;
    private ThreadPoolExecutor pool;
    private ScheduledExecutorService poller;
    private Semaphore slots;

    private record Running(Future<?> future, long startedNanos) {}

    public OutboxWorker(OutboxProcessor processor, OutboxStore store, BulkMateProperties props, Clock clock) {
        this.processor = processor;
        this.store = store;
        this.props = props;
        this.clock = clock;
    }

    @Override
    public void start() {
        int n = Math.max(1, props.outbox().concurrency());
        slots = new Semaphore(n);
        pool = new ThreadPoolExecutor(n, n, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(n), named("bulkmate-outbox-"));
        poller = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(named("bulkmate-outbox-poller-"));
        active = true;
        lastTickMillis.set(System.currentTimeMillis());
        poller.scheduleWithFixedDelay(this::tick, 0, props.outbox().pollInterval().toMillis(), TimeUnit.MILLISECONDS);
        log.info("Outbox worker {} started: {} handler thread(s), batch {}, lease {}", processor.instanceId(), n, props.outbox().batchSize(), props.outbox().lease());
    }

    /** One claim per poll would cap throughput at concurrency / poll-interval (4 events a second by default); keep claiming while work is waiting. */
    private static final long TICK_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(5);

    void tick() {
        lastTickMillis.set(System.currentTimeMillis());
        try {
            long until = System.nanoTime() + TICK_BUDGET_NANOS;
            while (active && System.nanoTime() < until) {
                interruptOverruns();
                if (!slots.tryAcquire(1, props.outbox().pollInterval().toMillis(), TimeUnit.MILLISECONDS)) break;   // every handler is busy
                slots.release();
                int want = Math.min(slots.availablePermits(), props.outbox().batchSize());
                if (want == 0) continue;
                List<OutboxStore.Claimed> claimed = processor.claim(want);
                for (OutboxStore.Claimed c : claimed) dispatch(c.event());
                lastTickMillis.set(System.currentTimeMillis());
                if (claimed.size() < want) break;                                     // the queue is empty for now
            }
            if (ticks.incrementAndGet() % 600 == 0) {
                int gone = store.deleteCompletedBefore(Instant.now(clock).minus(props.outbox().completedRetention()), 1000);
                if (gone > 0) log.info("Outbox cleanup removed {} completed event(s)", gone);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {                       // database outage etc.: keep polling, recover by itself
            log.warn("Outbox poll failed ({}); will retry", t.getClass().getSimpleName());
        }
    }

    private void dispatch(OutboxEvent e) {
        slots.acquireUninterruptibly();
        try {
            Future<?> f = pool.submit(() -> {
                try {
                    processor.execute(e);
                } finally {
                    running.remove(e.id());
                    slots.release();
                }
            });
            running.put(e.id(), new Running(f, System.nanoTime()));
        } catch (RejectedExecutionException ex) {
            slots.release();                          // shutting down: the lease will expire and the event be re-claimed
        }
    }

    private void interruptOverruns() {
        long limit = props.outbox().handlerTimeout().toNanos();
        long now = System.nanoTime();
        running.forEach((id, r) -> {
            if (now - r.startedNanos() > limit && !r.future().isDone()) {
                log.warn("Outbox event {} exceeded its {} handler budget; interrupting", id, props.outbox().handlerTimeout());
                r.future().cancel(true);
            }
        });
    }

    @Override
    public void stop() {
        stop(() -> { });
    }

    @Override
    public void stop(Runnable callback) {
        if (!active) {
            callback.run();
            return;
        }
        active = false;
        poller.shutdown();
        pool.shutdown();
        try {
            Duration grace = props.outbox().shutdownGrace();
            if (!pool.awaitTermination(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("Outbox worker: {} handler(s) still running after {}; interrupting (their leases will expire)", running.size(), grace);
                pool.shutdownNow();
                pool.awaitTermination(3, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("Outbox worker stopped");
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return active;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 2000;               // stops after the web server stopped accepting requests, before the pool closes
    }

    /** For health: millis since the poll loop last ticked. */
    public long millisSinceLastTick() {
        return System.currentTimeMillis() - lastTickMillis.get();
    }

    public int inFlight() {
        return running.size();
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + n.incrementAndGet());
            t.setDaemon(false);
            return t;
        };
    }
}
