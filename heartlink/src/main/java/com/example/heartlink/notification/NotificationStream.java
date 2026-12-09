package com.example.heartlink.notification;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.common.observability.MetricPort;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

@Component
@EnableScheduling
public class NotificationStream implements UserEventStream {
    private static final Logger log = LoggerFactory.getLogger(NotificationStream.class);
    private final Map<Long, Set<Connection>> connections = new HashMap<>();
    private final Clock clock;
    private final MetricPort metrics;
    private final NotificationStreamProperties limits;
    private final LongFunction<SseEmitter> emitterFactory;
    private final ThreadPoolExecutor writers;
    private int activeConnections;
    private boolean stopping;

    @Autowired
    public NotificationStream(Clock clock, MetricPort metrics, MeterRegistry registry, NotificationStreamProperties limits) {
        this(clock, metrics, registry, limits, SseEmitter::new);
    }

    NotificationStream(Clock clock, MetricPort metrics, MeterRegistry registry, NotificationStreamProperties limits,
                       LongFunction<SseEmitter> emitterFactory) {
        this.clock = clock;
        this.metrics = metrics;
        this.limits = limits;
        this.emitterFactory = emitterFactory;
        int workers = Math.min(limits.writerThreads(), limits.maximumConnections());
        writers = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(limits.maximumConnections()), Thread.ofPlatform().daemon()
                .name("heartlink-sse-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
        Gauge.builder("heartlink.sse.connections", this, NotificationStream::activeConnections).register(registry);
        Gauge.builder("heartlink.sse.dispatch.active", writers, ThreadPoolExecutor::getActiveCount).register(registry);
        Gauge.builder("heartlink.sse.dispatch.threads", writers, ThreadPoolExecutor::getPoolSize).register(registry);
        Gauge.builder("heartlink.sse.dispatch.queued", writers, pool -> pool.getQueue().size()).register(registry);
    }

    Connection subscribe(long userId, Instant expiresAt) {
        long timeout = Duration.between(clock.instant(), expiresAt).toMillis();
        if (timeout <= 0) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Access token has expired");
        }
        synchronized (connections) {
            var clients = connections.getOrDefault(userId, Set.of());
            if (clients.size() >= limits.maximumPerUser()) {
                metrics.increment(MetricPort.Event.SSE_CONNECTION_REJECTED, MetricPort.Outcome.FAILURE);
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "SSE_USER_LIMIT", "Too many streams for this user");
            }
            if (stopping || activeConnections >= limits.maximumConnections()) {
                metrics.increment(MetricPort.Event.SSE_CONNECTION_REJECTED, MetricPort.Outcome.FAILURE);
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SSE_CAPACITY_EXHAUSTED", "Stream capacity is full");
            }

            var connection = new Connection(userId, expiresAt, emitterFactory.apply(timeout));
            connection.pending.addLast(new Frame(SseEmitter.event().comment("connected").reconnectTime(3000), false));
            connection.emitter.onCompletion(() -> remove(connection));
            connection.emitter.onError(error -> remove(connection));
            connection.emitter.onTimeout(() -> {
                requestClose(connection);
                // The servlet container may already have completed the async response at this point.
                remove(connection);
            });
            connections.computeIfAbsent(userId, ignored -> new HashSet<>()).add(connection);
            activeConnections++;
            return connection;
        }
    }

    void start(Connection connection) {
        synchronized (connection) {
            connection.ready = true;
            schedule(connection);
        }
    }

    @Override
    public void publish(long userId, String eventName, Long eventId, Object payload) {
        List<Connection> clients;
        synchronized (connections) {
            clients = List.copyOf(connections.getOrDefault(userId, Set.of()));
        }
        for (var connection : clients) {
            var event = SseEmitter.event();
            if (eventId != null) {
                event.id(eventId.toString());
            }
            event.name(eventName).data(payload);
            synchronized (connection) {
                if (connection.finished || connection.closing) {
                    continue;
                }
                if (connection.pending.size() >= limits.pendingPerConnection()) {
                    metrics.increment(MetricPort.Event.SSE_QUEUE_OVERFLOW, MetricPort.Outcome.FAILURE);
                    requestClose(connection);
                } else {
                    connection.pending.addLast(new Frame(event, "match.created".equals(eventName)));
                    schedule(connection);
                }
            }
        }
    }

    @TransactionalEventListener
    public void onNotificationsCreated(NotificationsCreated event) {
        for (var delivery : event.deliveries()) {
            var notification = delivery.notification();
            publish(delivery.userId(), "match.created", notification.id(), new MatchEvent(notification.id(), notification.matchId()));
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void heartbeat() {
        for (var connection : snapshot()) {
            synchronized (connection) {
                if (!clock.instant().isBefore(connection.expiresAt)) {
                    requestClose(connection);
                } else if (connection.ready && !connection.closing && !connection.finished && !connection.scheduled) {
                    connection.pending.addLast(new Frame(SseEmitter.event().comment("heartbeat"), false));
                    schedule(connection);
                } else if (connection.closing) {
                    schedule(connection);
                }
            }
        }
    }

    // Called under the connection monitor. No sender or emitter write lock is taken here.
    private void schedule(Connection connection) {
        if (connection.scheduled || connection.finished || (!connection.ready && !connection.closing)
                || (connection.pending.isEmpty() && !connection.closing)) {
            return;
        }
        try {
            connection.scheduled = true;
            writers.execute(connection.drain);
        } catch (RejectedExecutionException exception) {
            connection.scheduled = false;
            connection.closing = true;
            connection.pending.clear();
            metrics.increment(MetricPort.Event.SSE_DISPATCH_REJECTED, MetricPort.Outcome.FAILURE);
            closeAfterDispatchFailure(connection);
        }
    }

    private void closeAfterDispatchFailure(Connection connection) {
        try {
            connection.emitter.complete();
        } catch (RuntimeException closeFailure) {
            log.debug("Notification stream close after dispatch rejection failed", closeFailure);
        } finally {
            // SseEmitter callbacks are container-owned and may not run for a rejected task.
            remove(connection);
        }
    }

    private void drain(Connection connection) {
        Frame frame;
        synchronized (connection) {
            if (connection.finished) {
                return;
            }
            frame = connection.closing || !clock.instant().isBefore(connection.expiresAt)
                    ? null : connection.pending.pollFirst();
            if (frame == null) {
                connection.closing = true;
                connection.pending.clear();
            }
        }
        if (frame == null) {
            completeAndRemove(connection);
            return;
        }

        try {
            connection.emitter.send(frame.body());
            recordMatchDelivery(frame, true);
        } catch (IOException exception) {
            // The servlet container owns completion after a network write fails.
            recordMatchDelivery(frame, false);
            log.debug("Notification stream write failed", exception);
            remove(connection);
            return;
        } catch (RuntimeException exception) {
            recordMatchDelivery(frame, false);
            log.debug("Notification stream delivery failed", exception);
            try {
                connection.emitter.completeWithError(exception);
            } finally {
                // A mocked/container emitter is not required to invoke onCompletion here.
                remove(connection);
            }
            return;
        }

        synchronized (connection) {
            if (!connection.closing) {
                connection.scheduled = false;
                // Yield the worker after each frame so other connections can make progress.
                schedule(connection);
                return;
            }
        }
        completeAndRemove(connection);
    }

    private void completeAndRemove(Connection connection) {
        try {
            connection.emitter.complete();
        } finally {
            remove(connection);
        }
    }

    private void recordMatchDelivery(Frame frame, boolean sent) {
        if (frame.matchEvent()) {
            metrics.increment(sent ? MetricPort.Event.NOTIFICATION_DELIVERED : MetricPort.Event.NOTIFICATION_DELIVERY_FAILED,
                    sent ? MetricPort.Outcome.SUCCESS : MetricPort.Outcome.FAILURE);
        }
    }

    private void requestClose(Connection connection) {
        synchronized (connection) {
            connection.closing = true;
            connection.pending.clear();
            schedule(connection);
        }
    }

    private void remove(Connection connection) {
        synchronized (connection) {
            if (connection.finished) {
                return;
            }
            connection.finished = true;
            connection.pending.clear();
            writers.remove(connection.drain);
        }
        synchronized (connections) {
            var clients = connections.get(connection.userId);
            clients.remove(connection);
            activeConnections--;
            if (clients.isEmpty()) {
                connections.remove(connection.userId);
            }
        }
    }

    private List<Connection> snapshot() {
        synchronized (connections) {
            return connections.values().stream().flatMap(Set::stream).toList();
        }
    }

    private int activeConnections() {
        synchronized (connections) {
            return activeConnections;
        }
    }

    @PreDestroy
    public void shutdown() {
        synchronized (connections) {
            if (stopping) {
                return;
            }
            stopping = true;
        }
        snapshot().forEach(this::requestClose);
        writers.shutdown();
    }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        shutdown();
    }

    final class Connection {
        private final long userId;
        private final Instant expiresAt;
        private final SseEmitter emitter;
        private final ArrayDeque<Frame> pending = new ArrayDeque<>();
        private final Runnable drain = () -> NotificationStream.this.drain(this);
        private boolean ready;
        private boolean scheduled;
        private boolean closing;
        private boolean finished;

        private Connection(long userId, Instant expiresAt, SseEmitter emitter) {
            this.userId = userId;
            this.expiresAt = expiresAt;
            this.emitter = emitter;
        }

        SseEmitter emitter() {
            return emitter;
        }
    }

    private record Frame(SseEmitter.SseEventBuilder body, boolean matchEvent) { }

    private record MatchEvent(@JsonProperty("notification_id") Long notificationId,
                              @JsonProperty("match_id") Long matchId) { }
}
