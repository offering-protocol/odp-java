package org.offeringprotocol.odp.directory;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ReadRetryTest {
    private static final HttpRequest REQUEST = HttpRequest.newBuilder(URI.create("https://example.com/odp/offerings"))
            .GET()
            .build();
    private static final Instant NOW = Instant.parse("2026-09-21T12:00:00Z");

    @Test
    void honorsDelayAndStopsAfterThreeRetries() throws Exception {
        AtomicLong time = new AtomicLong();
        List<Long> waits = new ArrayList<>();
        ReadRetry retry = retry(time, waits);
        AtomicInteger calls = new AtomicInteger();
        HttpResponse<byte[]> result = retry.send(REQUEST, request -> {
            calls.incrementAndGet();
            return response(429, "2");
        });
        assertEquals(429, result.statusCode());
        assertEquals(4, calls.get());
        assertEquals(List.of(2000L, 2000L, 2000L), waits);
    }

    @Test
    void respectsOperationBudgetAndDoesNotRetryOtherStatuses() throws Exception {
        for (int status : List.of(200, 304, 400, 401, 402, 403, 404, 410, 422, 500)) {
            AtomicInteger calls = new AtomicInteger();
            retry(new AtomicLong(), new ArrayList<>()).send(REQUEST, request -> {
                calls.incrementAndGet();
                return response(status, "0");
            });
            assertEquals(1, calls.get());
        }
        AtomicLong time = new AtomicLong();
        List<Long> waits = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        retry(time, waits).send(REQUEST, request -> {
            calls.incrementAndGet();
            time.addAndGet(5_000_000_000L);
            return response(503, "20");
        });
        assertEquals(2, calls.get());
        assertEquals(List.of(20_000L), waits);
    }

    @Test
    void parsesHttpDateAndRejectsInvalidOrExcessiveDelays() throws Exception {
        for (String value :
                List.of("60", "31", "999999999999999999999999", "9223372036854775807", "-1", "1.5", "bad")) {
            List<Long> waits = new ArrayList<>();
            AtomicInteger calls = new AtomicInteger();
            retry(new AtomicLong(), waits).send(REQUEST, request -> {
                calls.incrementAndGet();
                return response(429, value);
            });
            assertEquals(1, calls.get(), value);
            assertTrue(waits.isEmpty());
        }
        List<Long> waits = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        retry(new AtomicLong(), waits)
                .send(
                        REQUEST,
                        request -> calls.getAndIncrement() == 0
                                ? response(503, "Mon, 21 Sep 2026 12:00:02 GMT")
                                : response(200, null));
        assertEquals(List.of(2000L), waits);
    }

    @Test
    void acceptsAllHttpDateFormsAndTreatsPastDatesAsImmediate() throws Exception {
        for (String value : List.of("Monday, 21-Sep-26 12:00:02 GMT", "Mon Sep 21 12:00:02 2026")) {
            List<Long> waits = new ArrayList<>();
            AtomicInteger calls = new AtomicInteger();
            retry(new AtomicLong(), waits)
                    .send(
                            REQUEST,
                            request -> calls.getAndIncrement() == 0 ? response(503, value) : response(200, null));
            assertEquals(List.of(2000L), waits, value);
        }
        for (String value : List.of("Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994")) {
            List<Long> waits = new ArrayList<>();
            AtomicInteger calls = new AtomicInteger();
            retry(new AtomicLong(), waits)
                    .send(
                            REQUEST,
                            request -> calls.getAndIncrement() == 0 ? response(503, value) : response(200, null));
            assertEquals(List.of(0L), waits, value);
        }
    }

    @Test
    void usesJitterOnlyForMissing503Delay() throws Exception {
        List<Long> waits = new ArrayList<>();
        retry(new AtomicLong(), waits).send(REQUEST, request -> response(503, null));
        assertEquals(List.of(500L, 1000L, 2000L), waits);
        waits.clear();
        retry(new AtomicLong(), waits).send(REQUEST, request -> response(429, null));
        assertTrue(waits.isEmpty());
        retry(new AtomicLong(), waits)
                .send(REQUEST, request -> Stub.reply(request, 503, "", Map.of("Retry-After", List.of("0", "1"))));
        assertTrue(waits.isEmpty());
    }

    @Test
    void sharesBudgetAcrossRedirectRequests() throws Exception {
        ReadRetry retry = retry(new AtomicLong(), new ArrayList<>());
        AtomicInteger calls = new AtomicInteger();
        retry.send(REQUEST, request -> calls.getAndIncrement() < 2 ? response(503, "0") : response(302, null));
        AtomicInteger redirectedCalls = new AtomicInteger();
        retry.send(REQUEST, request -> {
            redirectedCalls.incrementAndGet();
            return response(503, "0");
        });
        assertEquals(2, redirectedCalls.get());
    }

    @Test
    void doesNotRetryTransportFailureOrInterruptions() {
        ReadRetry retry = retry(new AtomicLong(), new ArrayList<>());
        AtomicInteger calls = new AtomicInteger();
        assertThrows(
                java.io.UncheckedIOException.class,
                () -> retry.send(REQUEST, request -> {
                    calls.incrementAndGet();
                    throw new java.io.UncheckedIOException(new IOException("connection closed"));
                }));
        assertEquals(1, calls.get());
        ReadRetry interrupted = new ReadRetry(
                ReadRetryPolicy.DEFAULT,
                System::nanoTime,
                () -> NOW,
                milliseconds -> {
                    throw new InterruptedException();
                },
                () -> 0.5);
        assertThrows(IllegalStateException.class, () -> interrupted.send(REQUEST, request -> response(503, "0")));
        try {
            assertTrue(Thread.currentThread().isInterrupted());
            assertThrows(IllegalStateException.class, () -> retry.send(REQUEST, request -> fail("must not send")));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void doesNotSendAfterSleepOvershootsDeadline() throws Exception {
        AtomicLong time = new AtomicLong();
        ReadRetry retry = new ReadRetry(
                ReadRetryPolicy.DEFAULT, time::get, () -> NOW, milliseconds -> time.set(31_000_000_000L), () -> 0.5);
        AtomicInteger calls = new AtomicInteger();
        retry.send(REQUEST, request -> {
            calls.incrementAndGet();
            return response(503, "1");
        });
        assertEquals(1, calls.get());
    }

    @Test
    void shorterDeadlineBoundsWaitAndPerAttemptTimeout() {
        var time = new AtomicLong();
        var waits = new ArrayList<Long>();
        var retry = new ReadRetry(
                new ReadRetryPolicy(3, Duration.ofSeconds(30), Duration.ofSeconds(3)),
                time::get,
                () -> NOW,
                wait -> {
                    waits.add(wait);
                    time.addAndGet(wait * 1_000_000);
                },
                () -> 0.5);
        List<Duration> timeouts = new ArrayList<>();
        var result = retry.send(REQUEST, request -> {
            timeouts.add(request.timeout().orElseThrow());
            return response(503, "2");
        });
        assertEquals(503, result.statusCode());
        assertEquals(List.of(2000L), waits);
        assertEquals(List.of(Duration.ofSeconds(3), Duration.ofSeconds(1)), timeouts);
        time.set(3_000_000_000L);
        assertThrows(IllegalStateException.class, () -> retry.send(REQUEST, request -> fail("expired deadline")));
    }

    @Test
    void rejectsPoliciesBeyondProtocolLimits() {
        assertThrows(IllegalArgumentException.class, () -> new ReadRetryPolicy(4, Duration.ZERO, null));
        assertThrows(IllegalArgumentException.class, () -> new ReadRetryPolicy(-1, Duration.ZERO, null));
        assertThrows(IllegalArgumentException.class, () -> new ReadRetryPolicy(1, Duration.ofSeconds(31), null));
        assertThrows(IllegalArgumentException.class, () -> new ReadRetryPolicy(1, Duration.ofSeconds(-1), null));
        assertThrows(
                IllegalArgumentException.class, () -> new ReadRetryPolicy(1, Duration.ofSeconds(2), Duration.ZERO));
    }

    private static ReadRetry retry(AtomicLong time, List<Long> waits) {
        return new ReadRetry(
                ReadRetryPolicy.DEFAULT,
                time::get,
                () -> NOW.plusNanos(time.get()),
                milliseconds -> {
                    waits.add(milliseconds);
                    time.addAndGet(milliseconds * 1_000_000);
                },
                () -> 0.5);
    }

    private static HttpResponse<byte[]> response(int status, String delay) {
        return Stub.reply(REQUEST, status, "", delay == null ? Map.of() : Map.of("Retry-After", List.of(delay)));
    }
}
