package org.offeringprotocol.odp.directory;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Function;
import java.util.function.Supplier;

/** Limits for one synchronous discovery read. A null timeout leaves the transport timeout in effect. */
public record ReadRetryPolicy(int maxRetries, Duration maxWait, Duration timeout) {
    private static final ThreadLocal<ReadRetry> ACTIVE = new ThreadLocal<>();
    public static final ReadRetryPolicy DEFAULT = new ReadRetryPolicy(3, Duration.ofSeconds(30), null);

    public ReadRetryPolicy {
        if (maxRetries < 0 || maxRetries > 3) throw new IllegalArgumentException("maxRetries must be from 0 through 3");
        if (maxWait.isNegative() || maxWait.compareTo(Duration.ofSeconds(30)) > 0)
            throw new IllegalArgumentException("maxWait must be from zero through 30 seconds");
        if (timeout != null
                && (timeout.isNegative()
                        || timeout.isZero()
                        || timeout.compareTo(Duration.ofNanos(Long.MAX_VALUE)) > 0))
            throw new IllegalArgumentException("timeout must be a positive duration in nanoseconds");
    }

    /** Nested reads on the calling thread share the outermost policy and budget. */
    public <T> T execute(Supplier<T> read) {
        if (ACTIVE.get() != null) return read.get();
        ACTIVE.set(new ReadRetry(this));
        try {
            return read.get();
        } finally {
            ACTIVE.remove();
        }
    }

    /** Apply this budget to a single read-only HTTP request, including retries of that request. */
    public HttpResponse<byte[]> execute(HttpRequest request, Function<HttpRequest, HttpResponse<byte[]>> attempt) {
        return execute(() -> ACTIVE.get().send(request, attempt));
    }
}
