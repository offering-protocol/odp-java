package org.offeringprotocol.odp.directory;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One retry budget for a read-only ODP operation, including its redirects. */
final class ReadRetry {
    private final ReadRetryPolicy policy;
    private static final int SINGLE_HEADER = 1;
    private static final DateTimeFormatter RFC850 =
            DateTimeFormatter.ofPattern("dd-MMM-uu HH:mm:ss zzz", Locale.ENGLISH);
    private static final DateTimeFormatter ASCTIME = DateTimeFormatter.ofPattern(
                    "EEE MMM d HH:mm:ss uuuu", Locale.ENGLISH)
            .withZone(ZoneOffset.UTC);
    private final LongSupplier nanos;
    private final Supplier<Instant> clock;
    private final Sleeper sleeper;
    private final DoubleSupplier jitter;
    private final long started;
    private int retries;

    ReadRetry(ReadRetryPolicy policy) {
        this(
                policy,
                System::nanoTime,
                Instant::now,
                Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble());
    }

    ReadRetry(
            ReadRetryPolicy policy,
            LongSupplier nanos,
            Supplier<Instant> clock,
            Sleeper sleeper,
            DoubleSupplier jitter) {
        this.policy = policy;
        this.nanos = nanos;
        this.clock = clock;
        this.sleeper = sleeper;
        this.jitter = jitter;
        this.started = nanos.getAsLong();
    }

    HttpResponse<byte[]> send(HttpRequest request, Function<HttpRequest, HttpResponse<byte[]>> attempt) {
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("ODP request was interrupted");
            long remaining = remainingNanos();
            if (remaining <= 0) throw new IllegalStateException("ODP read deadline exceeded");
            HttpRequest bounded = request;
            if (remaining < request.timeout().map(Duration::toNanos).orElse(Long.MAX_VALUE)) {
                bounded = HttpRequest.newBuilder(request, (name, value) -> true)
                        .timeout(Duration.ofNanos(remaining))
                        .build();
            }
            HttpResponse<byte[]> response = attempt.apply(bounded);
            int status = response.statusCode();
            if ((status != 429 && status != 503) || retries == policy.maxRetries()) return response;
            long delay = delay(response);
            long waitLeft = policy.maxWait().toNanos() - (nanos.getAsLong() - started);
            if (delay < 0 || waitLeft <= 0 || delay > waitLeft / 1_000_000 || delay * 1_000_000 >= remainingNanos())
                return response;
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("ODP request was interrupted");
            try {
                sleeper.sleep(delay);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("ODP request was interrupted", exception);
            }
            if (nanos.getAsLong() - started > policy.maxWait().toNanos() || remainingNanos() <= 0) return response;
            retries++;
        }
    }

    private long remainingNanos() {
        return policy.timeout() == null ? Long.MAX_VALUE : policy.timeout().toNanos() - (nanos.getAsLong() - started);
    }

    private long delay(HttpResponse<byte[]> response) {
        var values = response.headers().allValues("Retry-After");
        if (values.isEmpty()) {
            return response.statusCode() == 503 ? (long) (1000L * (1L << retries) * jitter.getAsDouble()) : -1;
        }
        if (values.size() != SINGLE_HEADER) {
            return -1;
        }
        String value = values.get(0).strip();
        try {
            if (value.matches("[0-9]+")) {
                return Math.multiplyExact(Long.parseLong(value), 1000L);
            }
            Instant target = httpDate(value);
            long milliseconds =
                    Math.subtractExact(target.toEpochMilli(), clock.get().toEpochMilli());
            return Math.max(0, milliseconds);
        } catch (NumberFormatException | ArithmeticException | DateTimeParseException exception) {
            return -1;
        }
    }

    private Instant httpDate(String value) {
        try {
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant();
        } catch (DateTimeParseException exception) {
            if (value.matches("[A-Za-z]+, [0-9]{2}-[A-Za-z]{3}-[0-9]{2} .*")) {
                ZonedDateTime date = ZonedDateTime.parse(value.substring(value.indexOf(',') + 2), RFC850);
                if (date.toInstant()
                        .isAfter(
                                clock.get().atZone(ZoneOffset.UTC).plusYears(50).toInstant())) {
                    date = date.minusYears(100);
                }
                return date.toInstant();
            }
            return Instant.from(ASCTIME.parse(value.replaceAll(" +", " ")));
        }
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long milliseconds) throws InterruptedException;
    }
}
