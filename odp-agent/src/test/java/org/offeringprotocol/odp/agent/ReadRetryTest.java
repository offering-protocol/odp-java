package org.offeringprotocol.odp.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.offeringprotocol.odp.directory.ReadRetryPolicy;

class ReadRetryTest {
    @Test
    void independentOperationsRecoverAfterFailureAndInterruption() {
        var calls = new AtomicInteger();
        var client = OdpServiceClient.create(URI.create("https://example.com"), request -> {
            if (request.uri().getPath().equals("/.well-known/odp"))
                return Responses.ok(request, Responses.SERVICE_DOCUMENT);
            calls.incrementAndGet();
            return Responses.of(request, 503, "", Map.of("Retry-After", List.of("0")));
        });
        var disabled = new ReadRetryPolicy(0, Duration.ZERO, null);
        var failure = assertThrows(
                OdpRequestException.class, () -> disabled.execute(() -> client.listOfferings(null, null, null)));
        assertEquals(503, failure.status());
        assertEquals(1, calls.get());
        Thread.currentThread().interrupt();
        try {
            assertThrows(
                    IllegalStateException.class, () -> disabled.execute(() -> client.listOfferings(null, null, null)));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, calls.get());
        for (int i = 1; i <= 2; i++) {
            assertThrows(OdpRequestException.class, () -> client.getOffering("one", null, null));
            assertEquals(1 + 4 * i, calls.get());
        }
    }

    @Test
    void onlyTheRedirectTargetRetriesWithinRemainingBudget() {
        List<String> paths = new ArrayList<>();
        var policy = new ReadRetryPolicy(2, Duration.ofSeconds(10), Duration.ofSeconds(5));
        var error = assertThrows(
                OdpRequestException.class,
                () -> policy.execute(() -> OdpServiceClient.create(URI.create("https://example.com"), request -> {
                    assertTrue(request.timeout().orElseThrow().compareTo(Duration.ofSeconds(5)) <= 0);
                    paths.add(request.uri().getPath());
                    if (paths.size() == 2)
                        return Responses.of(request, 302, "", Map.of("Location", List.of("/target")));
                    return Responses.of(request, 429, "", Map.of("Retry-After", List.of("0")));
                })));
        assertEquals(429, error.status());
        assertEquals(List.of("/.well-known/odp", "/.well-known/odp", "/target", "/target"), paths);
    }

    @Test
    void capabilityRetriesConsumeSearchBudget() {
        List<String> calls = new ArrayList<>();
        var document = Responses.SERVICE_DOCUMENT.replace(
                "\"http\":", "\"search_capabilities\":{\"filters\":{\"linked\":{\"href\":\"/filters\"}}},\"http\":");
        var client = OdpServiceClient.create(URI.create("https://example.com"), request -> {
            if (request.uri().getPath().equals("/.well-known/odp")) return Responses.ok(request, document);
            calls.add(request.method());
            if (calls.size() == 2)
                return Responses.ok(
                        request,
                        "{\"odp_version\":\"1.0\",\"items\":[{\"id\":\"color\",\"type\":\"string\",\"operators\":[\"eq\"],\"refinable\":true,\"title\":\"Color\",\"description\":\"Color\"}]}");
            return Responses.of(request, 503, "", Map.of("Retry-After", List.of("0")));
        });
        var search = org.offeringprotocol.odp.core.OdpJson.parseOfferingSearchRequest("""
            {"odp_version":"1.0","query":"plants","refinements":["color"]}
            """);
        var policy = new ReadRetryPolicy(1, Duration.ofSeconds(10), null);
        var error = assertThrows(
                OdpRequestException.class, () -> policy.execute(() -> client.searchOfferings(search, null, null)));
        assertEquals(503, error.status());
        assertEquals(List.of("GET", "GET", "POST"), calls);
    }

    @Test
    void actualClientRetriesReadOnlyPostAndPreservesRequest() {
        AtomicInteger calls = new AtomicInteger();
        List<HttpRequest> attempts = new ArrayList<>();
        OdpServiceClient client = OdpServiceClient.create(URI.create("https://example.com"), request -> {
            if (request.uri().getPath().equals("/.well-known/odp")) {
                return Responses.ok(request, Responses.SERVICE_DOCUMENT);
            }
            attempts.add(request);
            return calls.getAndIncrement() == 0
                    ? Responses.of(request, 429, "", Map.of("Retry-After", List.of("0")))
                    : Responses.ok(request, "{\"odp_version\":\"1.0\",\"items\":[]}");
        });
        client.searchOfferings(
                new org.offeringprotocol.odp.core.SearchRequests.Offerings(
                        "1.0", "plants", null, null, null, null, null, null),
                null,
                null);
        assertEquals(2, attempts.size());
        assertEquals("POST", attempts.get(0).method());
        assertSame(attempts.get(0), attempts.get(1));
    }
}
