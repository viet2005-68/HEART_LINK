package com.example.heartlink.notification;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.common.observability.MetricPort;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class NotificationStreamTests {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant EXPIRES = NOW.plusSeconds(60);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MetricPort metrics = mock(MetricPort.class);
    private final LinkedBlockingQueue<Sink> fixtures = new LinkedBlockingQueue<>();

    @Test
    void boundsBothSubscriptionScopesAndReleasesCapacityOnlyOnce() throws Exception {
        var stream = stream(2, 1, 1, 4);
        try {
            var first = connect(stream, 1);
            assertRejected(() -> stream.subscribe(1, EXPIRES), 429, "SSE_USER_LIMIT");
            var other = connect(stream, 2);
            assertRejected(() -> stream.subscribe(3, EXPIRES), 503, "SSE_CAPACITY_EXHAUSTED");
            assertThat(connections()).isEqualTo(2);

            first.completion.run();
            first.completion.run();
            assertThat(connections()).isEqualTo(1);
            var replacement = connect(stream, 3);
            other.completion.run();
            replacement.completion.run();
            assertThat(connections()).isZero();
        } finally {
            stream.shutdown();
        }
    }

    @Test
    void preservesOrderForBothDevicesAndStartsSendingOnlyAfterMvcIsReady() throws Exception {
        var stream = stream(3, 2, 2, 4);
        try {
            var first = fixture();
            var pending = stream.subscribe(1, EXPIRES);
            var second = connect(stream, 1);
            var outsider = connect(stream, 2);

            stream.publish(1, "dummy.created", 41L, "one");
            stream.publish(1, "dummy.created", 42L, "two");
            assertThat(first.sent).isEmpty();
            stream.start(pending);

            for (var device : List.of(first, second)) {
                assertThat(device.next()).contains(":connected");
                assertThat(device.next()).contains("id:41", "event:dummy.created", "one");
                assertThat(device.next()).contains("id:42", "event:dummy.created", "two");
                assertThat(device.writerNames).allMatch(name -> name.startsWith("heartlink-sse-"));
            }
            assertThat(outsider.next()).contains(":connected");
            assertThat(outsider.sent.poll(150, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            stream.shutdown();
        }
    }

    @Test
    void mailboxOverflowReturnsWithoutWaitingForTheWriterAndClosesOnlyTheOverflowingConnection() throws Exception {
        var stream = stream(2, 1, 1, 1);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var slow = connect(stream, 1, event -> event.contains("id:1\n"), writing, release);
            var other = connect(stream, 2);
            assertThat(slow.next()).contains(":connected");
            assertThat(other.next()).contains(":connected");
            stream.publish(1, "dummy.created", 1L, "blocked");
            assertThat(writing.await(3, TimeUnit.SECONDS)).isTrue();

            CompletableFuture.runAsync(() -> {
                stream.publish(1, "dummy.created", 2L, "queued");
                stream.publish(1, "dummy.created", 3L, "overflow");
                stream.publish(2, "dummy.created", 4L, "other client");
            }).get(2, TimeUnit.SECONDS);
            assertThat(slow.closed).isNotDone();
            assertThat(connections()).isEqualTo(2);
            verify(metrics).increment(MetricPort.Event.SSE_QUEUE_OVERFLOW, MetricPort.Outcome.FAILURE);

            release.countDown();
            slow.closed.get(3, TimeUnit.SECONDS);
            assertThat(slow.next()).contains("id:1");
            assertThat(slow.sent).isEmpty();
            assertThat(other.next()).contains("id:4", "other client");
            assertThat(connections()).isEqualTo(1);
            var replacement = connect(stream, 1);
            assertThat(replacement.next()).contains(":connected");
        } finally {
            release.countDown();
            stream.shutdown();
        }
    }

    @Test
    void removesConnectionWhenEmitterFailsWithoutInvokingCompletionCallback() throws Exception {
        var stream = stream(1, 1, 1, 4);
        try {
            var failed = connect(stream, 1);
            assertThat(failed.next()).contains(":connected");
            doThrow(new IllegalStateException("writer failed"))
                    .when(failed.emitter).send(any(SseEmitter.SseEventBuilder.class));

            stream.publish(1, "dummy.created", 9L, "payload");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (connections() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(connections()).isZero();
            var replacement = connect(stream, 1);
            assertThat(replacement.next()).contains(":connected");
        } finally {
            stream.shutdown();
        }
    }

    private NotificationStream stream(int total, int perUser, int workers, int pending) {
        return new NotificationStream(Clock.fixed(NOW, ZoneOffset.UTC), metrics, registry,
                new NotificationStreamProperties(total, perUser, workers, pending), timeout -> fixtures.remove().emitter);
    }

    private Sink fixture() throws IOException {
        return fixture(event -> false, new CountDownLatch(0), new CountDownLatch(0));
    }

    private Sink fixture(Predicate<String> pause, CountDownLatch writing, CountDownLatch release) throws IOException {
        var sink = new Sink(pause, writing, release);
        fixtures.add(sink);
        return sink;
    }

    private Sink connect(NotificationStream stream, long userId) throws IOException {
        return connect(stream, userId, event -> false, new CountDownLatch(0), new CountDownLatch(0));
    }

    private Sink connect(NotificationStream stream, long userId, Predicate<String> pause,
                         CountDownLatch writing, CountDownLatch release) throws IOException {
        var sink = fixture(pause, writing, release);
        stream.start(stream.subscribe(userId, EXPIRES));
        return sink;
    }

    private double connections() {
        return registry.get("heartlink.sse.connections").gauge().value();
    }

    private void assertRejected(Runnable subscribe, int status, String code) {
        assertThatThrownBy(subscribe::run).isInstanceOfSatisfying(ApiException.class, exception -> {
            assertThat(exception.getStatus().value()).isEqualTo(status);
            assertThat(exception.getCode()).isEqualTo(code);
        });
    }

    private static final class Sink {
        private final SseEmitter emitter = mock(SseEmitter.class);
        private final LinkedBlockingQueue<String> sent = new LinkedBlockingQueue<>();
        private final List<String> writerNames = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Void> closed = new CompletableFuture<>();
        private Runnable completion;

        private Sink(Predicate<String> pause, CountDownLatch writing, CountDownLatch release) throws IOException {
            doAnswer(call -> {
                completion = call.getArgument(0);
                return null;
            }).when(emitter).onCompletion(any());
            doAnswer(call -> {
                SseEmitter.SseEventBuilder event = call.getArgument(0);
                var text = new StringBuilder();
                event.build().forEach(part -> text.append(part.getData()));
                if (pause.test(text.toString())) {
                    writing.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                }
                writerNames.add(Thread.currentThread().getName());
                sent.add(text.toString());
                return null;
            }).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
            doAnswer(call -> {
                completion.run();
                closed.complete(null);
                return null;
            }).when(emitter).complete();
        }

        private String next() throws InterruptedException {
            String event = sent.poll(3, TimeUnit.SECONDS);
            assertThat(event).isNotNull();
            return event;
        }
    }
}
