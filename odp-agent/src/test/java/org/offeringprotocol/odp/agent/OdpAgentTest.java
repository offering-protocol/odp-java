package org.offeringprotocol.odp.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.offeringprotocol.odp.core.SearchRequests;
import org.offeringprotocol.odp.directory.DirectoryClient;
import org.offeringprotocol.odp.directory.DirectoryEnvironment;
import org.offeringprotocol.odp.directory.DirectoryModels;

class OdpAgentTest {
    private static final String DIRECTORY_RESULTS = """
            {"items":[
            {"service_origin":"https://fast.example","name":"Fast","description":"Fast catalog",
            "language":"en","localizations":["en"],"indexed_at":"2026-08-02T00:00:00Z",
            "operations":[{"authentication":"not-required","name":"get-offering"},
            {"authentication":"not-required","name":"list-offerings"}]},
            {"service_origin":"https://slow.example","name":"Slow","description":"Slow catalog",
            "language":"en","localizations":["en"],"indexed_at":"2026-08-02T00:00:00Z",
            "operations":[{"authentication":"not-required","name":"get-offering"},
            {"authentication":"not-required","name":"list-offerings"}]}]}
            """;

    private static final String SEARCHING_DOCUMENT = """
            {"odp_version":"1.0","name":"Catalog","description":"A catalog.",
            "language":"en","localizations":["en"],"operations":[
            {"authentication":"not-required","name":"get-offering"},
            {"authentication":"not-required","name":"list-offerings"},
            {"authentication":"not-required","name":"search-offerings"}],
            "http":{"endpoint_base":"/odp"}}
            """;

    private static final String LISTING_DOCUMENT = """
            {"odp_version":"1.0","name":"Catalog","description":"A catalog.",
            "language":"en","localizations":["en"],"operations":[
            {"authentication":"not-required","name":"get-offering"},
            {"authentication":"not-required","name":"list-offerings"}],
            "http":{"endpoint_base":"/odp"}}
            """;

    @Test
    void reportsAnOfferingFromEveryServiceThatCanSearch() {
        OdpAgent agent = new OdpAgent(directory(), origin -> service(origin, SEARCHING_DOCUMENT));
        List<OdpAgent.DiscoveryEvent> events = agent.searchOfferings("gpu", 10, 5);
        assertEquals(2, events.size());
        OdpAgent.OfferingEvent first = assertInstanceOf(OdpAgent.OfferingEvent.class, events.get(0));
        assertEquals("https://fast.example", first.service().serviceOrigin());
        assertEquals("GPU", first.offering().name());
    }

    /** A Service that does not advertise search is passed over rather than reported as a failure. */
    @Test
    void skipsAServiceThatCannotSearch() {
        OdpAgent agent = new OdpAgent(directory(), origin -> service(origin, LISTING_DOCUMENT));
        assertTrue(agent.searchOfferings("gpu", 10, 5).isEmpty());
    }

    /** One Service failing is an issue against that Service, not the end of the search. */
    @Test
    void reportsAFailingServiceAsAnIssue() {
        OdpAgent agent = new OdpAgent(directory(), origin -> {
            if (origin.contains("slow")) {
                throw new IllegalStateException("Service stopped answering");
            }
            return service(origin, SEARCHING_DOCUMENT);
        });
        List<OdpAgent.DiscoveryEvent> events = agent.searchOfferings("gpu", 10, 5);
        assertEquals(2, events.size());
        OdpAgent.IssueEvent issue = assertInstanceOf(OdpAgent.IssueEvent.class, events.get(1));
        assertEquals("https://slow.example", issue.service().serviceOrigin());
        assertEquals("Service stopped answering", issue.message());
    }

    @Test
    void refusesBoundsOutsideWhatItWillTraverse() {
        OdpAgent agent = new OdpAgent(directory(), origin -> service(origin, SEARCHING_DOCUMENT));
        assertEquals(
                "maximumServices must be from 1 through 100",
                assertThrows(IllegalArgumentException.class, () -> agent.searchOfferings("gpu", 0, 5))
                        .getMessage());
        assertEquals(
                "maximumServices must be from 1 through 100",
                assertThrows(IllegalArgumentException.class, () -> agent.searchOfferings("gpu", 101, 5))
                        .getMessage());
        assertEquals(
                "offeringsPerService must be from 1 through 100",
                assertThrows(IllegalArgumentException.class, () -> agent.searchOfferings("gpu", 10, 0))
                        .getMessage());
        assertEquals(
                "offeringsPerService must be from 1 through 100",
                assertThrows(IllegalArgumentException.class, () -> agent.searchOfferings("gpu", 10, 101))
                        .getMessage());
    }

    @Test
    void requiresADirectoryAndAFactory() {
        assertThrows(NullPointerException.class, () -> new OdpAgent(null));
        assertThrows(NullPointerException.class, () -> new OdpAgent(directory(), null));
    }

    private static final DirectoryModels.SearchRequest SERVICES = new DirectoryModels.SearchRequest("plants", null, 2);
    private static final SearchRequests.Offerings SEARCH =
            new SearchRequests.Offerings("1.0", "gpu", null, null, null, null, List.of("kind"), 1);

    @Test
    void keepsTypedCountsOnTheInitialPageAndStopsAtTheItemCap() {
        var agent = new OdpAgent(directory(), origin -> {
            boolean fast = origin.contains("fast");
            String type = fast ? "string" : "boolean";
            String document = refiningDocument(type);
            return OdpServiceClient.create(URI.create(origin), request -> {
                String path = request.uri().getRawPath();
                if (path.equals("/.well-known/odp")) return Responses.ok(request, document);
                if (path.equals("/odp/offerings/search")) {
                    assertEquals("POST", request.method());
                    return Responses.ok(request, fast ? """
                        {"odp_version":"1.0","items":[{"id":"one","name":"One"}],"next":"/opaque?token=A%2FB","refinements":[{"filter_id":"kind","values":[{"value":"red","count":17}]}]}
                        """ : """
                        {"odp_version":"1.0","items":[],"refinements":[{"filter_id":"kind","values":[{"value":true,"count":9,"count_relation":"lower_bound"}]}]}
                        """);
                }
                assertEquals("GET", request.method());
                assertEquals("/opaque", path);
                assertEquals("token=A%2FB", request.uri().getRawQuery());
                return Responses.ok(request, """
                        {"odp_version":"1.0","items":[{"id":"two","name":"Two"}],"next":"/unexpected"}
                        """);
            });
        });
        var results = agent.searchOfferingResults(SERVICES, SEARCH, 2);
        assertEquals(2, results.size());
        var first = results.get(0);
        var second = results.get(1);
        assertTrue(first.issues().isEmpty(), first.issues().toString());
        assertTrue(second.issues().isEmpty(), second.issues().toString());
        assertEquals("https://fast.example", first.service().serviceOrigin());
        assertEquals("https://slow.example", second.service().serviceOrigin());
        assertEquals(2, first.offerings().size());
        assertEquals("two", first.offerings().get(1).id());
        assertTrue(second.offerings().isEmpty());
        assertEquals(1, first.refinements().size());
        assertEquals(1, second.refinements().size());
        var red = first.refinements().get(0).values().get(0);
        var available = second.refinements().get(0).values().get(0);
        assertEquals("red", red.value().asString());
        assertEquals(17, red.count());
        assertTrue(available.value().asBoolean(false));
        assertEquals(9, available.count());
        assertEquals("lower_bound", available.countRelation());
    }

    @Test
    void separatesAnEmptySearchFromAnIncompatibleService() {
        var agent = new OdpAgent(
                directory(),
                origin -> origin.contains("slow")
                        ? service(origin, SEARCHING_DOCUMENT)
                        : OdpServiceClient.create(
                                URI.create(origin),
                                request -> Responses.ok(
                                        request,
                                        request.uri().getPath().equals("/.well-known/odp")
                                                ? refiningDocument("string")
                                                : """
                        {"odp_version":"1.0","items":[]}
                        """)));
        var results = agent.searchOfferingResults(SERVICES, SEARCH, 1);
        assertTrue(results.get(0).issues().isEmpty());
        assertTrue(results.get(0).offerings().isEmpty());
        assertTrue(results.get(0).refinements().isEmpty());
        assertEquals("https://slow.example", results.get(1).service().serviceOrigin());
        assertEquals(1, results.get(1).issues().size());
        assertThrows(IllegalArgumentException.class, () -> agent.searchOfferingResults(SERVICES, SEARCH, 0));
        assertThrows(IllegalArgumentException.class, () -> agent.searchOfferingResults(SERVICES, SEARCH, 101));
    }

    private static String refiningDocument(String type) {
        return SEARCHING_DOCUMENT.replace("\"http\"", """
                        "search_capabilities":{"filters":{"inline":[{"id":"kind","title":"Kind","description":"Category","type":"%s","operators":["eq"],"refinable":true}]}},"http"
                        """.formatted(type));
    }

    @Test
    void preservesValidatedResultsAcrossServiceFailures() {
        for (String scenario : List.of("continuation", "retry", "first", "invalid", "cap", "interrupt")) {
            var calls = new ArrayList<String>();
            boolean retry = scenario.equals("retry");
            String delay = retry ? "0" : "60";
            var headers = Map.of("Retry-After", List.of(delay));
            var search = new SearchRequests.Offerings("1.0", "gpu", null, null, null, null, List.of("kind"), 10);
            var agent = new OdpAgent(
                    directory(),
                    origin -> OdpServiceClient.create(URI.create(origin), request -> {
                        String path = request.uri().getPath();
                        if (path.equals("/.well-known/odp")) return Responses.ok(request, refiningDocument("string"));
                        calls.add(request.uri().getHost() + path);
                        if (origin.contains("slow")) return Responses.ok(request, """
                        {"odp_version":"1.0","items":[{"id":"other","name":"Other"}]}
                        """);
                        if (scenario.equals("first")) return Responses.of(request, 429, "", headers);
                        if (path.equals("/next")) {
                            if (scenario.equals("interrupt")) throw new InterruptedException();
                            if (scenario.equals("invalid")) return Responses.ok(request, """
                            {"odp_version":"1.0","items":[{"id":"bad","name":"Bad"},{}]}
                            """);
                            return Responses.of(request, 429, "", headers);
                        }
                        var items = java.util.stream.IntStream.range(0, 10)
                                .mapToObj(i -> "{\"id\":\"item" + i + "\",\"name\":\"GPU\"}")
                                .toList();
                        return Responses.ok(request, """
                        {"odp_version":"1.0","items":[%s],"next":"/next","refinements":[{"filter_id":"kind","values":[{"value":"red","count":17}]}]}
                        """.formatted(String.join(",", items)));
                    }));
            String initial = "fast.example/odp/offerings/search";
            String other = "slow.example/odp/offerings/search";
            if (scenario.equals("interrupt")) {
                try {
                    assertThrows(IllegalStateException.class, () -> agent.searchOfferingResults(SERVICES, search, 11));
                    assertTrue(Thread.currentThread().isInterrupted());
                } finally {
                    Thread.interrupted();
                }
                assertEquals(List.of(initial, "fast.example/next"), calls);
                continue;
            }
            boolean cap = scenario.equals("cap");
            boolean first = scenario.equals("first");
            var results = agent.searchOfferingResults(SERVICES, search, cap ? 10 : 11);
            var expected = new ArrayList<>(List.of(initial));
            if (!first && !cap) expected.addAll(java.util.Collections.nCopies(retry ? 4 : 1, "fast.example/next"));
            expected.add(other);
            assertEquals(expected, calls);
            assertEquals(2, results.size());
            var a = results.get(0);
            assertEquals("https://fast.example", a.service().serviceOrigin());
            assertEquals(first ? 0 : 10, a.offerings().size());
            for (int i = 0; i < a.offerings().size(); i++)
                assertEquals("item" + i, a.offerings().get(i).id());
            assertEquals(first ? 0 : 1, a.refinements().size());
            if (!first) {
                var buckets = a.refinements().get(0).values();
                assertEquals(1, buckets.size());
                assertEquals(17, buckets.get(0).count());
            }
            assertEquals(cap ? 0 : 1, a.issues().size());
            if (first || retry || scenario.equals("continuation")) {
                var failure = a.issues().get(0).responseFailure();
                assertEquals(429, failure.status());
                assertEquals(List.of(delay), failure.headers().allValues("Retry-After"));
            }
            assertEquals("https://slow.example", results.get(1).service().serviceOrigin());
            assertEquals(1, results.get(1).offerings().size());
            assertTrue(results.get(1).refinements().isEmpty());
            assertEquals("other", results.get(1).offerings().get(0).id());
            assertTrue(results.get(1).issues().isEmpty());
        }
    }

    @Test
    void keepsInitialCountsWhenAContinuationFails() {
        var agent = new OdpAgent(
                directory(),
                origin -> OdpServiceClient.create(URI.create(origin), request -> {
                    if (request.uri().getPath().equals("/.well-known/odp"))
                        return Responses.ok(request, refiningDocument("string"));
                    if (request.uri().getPath().equals("/next") && origin.contains("slow"))
                        return Responses.of(request, 402, "", Map.of());
                    return Responses.ok(request, """
                        {"odp_version":"1.0","items":[{"id":"one","name":"One"}],"next":"/next","refinements":[{"filter_id":"kind","values":[{"value":"red","count":17}]}]}
                        """);
                }));
        var results = agent.searchOfferingResults(SERVICES, SEARCH, 2);
        for (var result : results) {
            assertEquals(1, result.offerings().size());
            assertEquals(1, result.refinements().size());
            assertEquals(17, result.refinements().get(0).values().get(0).count());
            assertEquals(1, result.issues().size());
        }
        assertEquals(402, results.get(1).issues().get(0).responseFailure().status());
    }

    @Test
    void groupRejectionAndContinuationFailureAreIndependent() {
        var calls = new ArrayList<String>();
        var agent = new OdpAgent(
                directory(),
                origin -> OdpServiceClient.create(URI.create(origin), request -> {
                    calls.add(request.method());
                    if (request.uri().getPath().equals("/.well-known/odp"))
                        return Responses.ok(request, refiningDocument(origin.contains("fast") ? "boolean" : "string"));
                    if (request.uri().getPath().equals("/next")) return Responses.of(request, 410, "", Map.of());
                    return Responses.ok(request, """
                {"odp_version":"1.0","items":[{"id":"one","name":"One"}],"next":"/next",
                "refinements":[{"filter_id":"kind","values":[{"value":"true","count":17}]}]}
                """);
                }));
        var results = agent.searchOfferingResults(SERVICES, SEARCH, 2);
        assertEquals(List.of("GET", "POST", "GET", "GET", "POST", "GET"), calls);
        var rejected = results.get(0);
        assertEquals(1, rejected.offerings().size());
        assertTrue(rejected.refinements().isEmpty());
        assertEquals("kind", rejected.issues().get(0).identifier());
        assertEquals(410, rejected.issues().get(1).responseFailure().status());
        assertEquals(17, results.get(1).refinements().get(0).values().get(0).count());
        assertEquals(410, results.get(1).issues().get(0).responseFailure().status());
    }

    @Test
    void exposesSizeFailuresOnBothAggregatePaths() {
        for (boolean inspection : new boolean[] {true, false}) {
            var agent = new OdpAgent(
                    directory(),
                    origin -> OdpServiceClient.create(
                            URI.create(origin),
                            request -> Responses.ok(
                                    request,
                                    !inspection && request.uri().getPath().equals("/.well-known/odp")
                                            ? refiningDocument("string")
                                            : "x".repeat(524_289))));
            var issue = assertInstanceOf(
                    OdpAgent.IssueEvent.class,
                    agent.searchOfferings("gpu", 2, 1).get(0));
            assertEquals("RESPONSE_LIMIT_EXCEEDED", issue.code());
            var result = agent.searchOfferingResults(SERVICES, SEARCH, 1).get(0);
            assertEquals("RESPONSE_LIMIT_EXCEEDED", result.issues().get(0).code());
            assertTrue(result.offerings().isEmpty());
        }
    }

    @Test
    void retainsOversizedCapabilityFailureWhenSearchCannotBeValidated() {
        var agent = new OdpAgent(
                directory(),
                origin -> OdpServiceClient.create(
                        URI.create(origin),
                        request -> Responses.ok(
                                request,
                                request.uri().getPath().equals("/.well-known/odp")
                                        ? SEARCHING_DOCUMENT.replace(
                                                "\"http\"",
                                                "\"search_capabilities\":{\"filters\":{\"linked\":{\"href\":\"/filters\"}}},\"http\"")
                                        : "x".repeat(524_289))));
        var result = agent.searchOfferingResults(SERVICES, SEARCH, 1).get(0);
        assertEquals("RESPONSE_LIMIT_EXCEEDED", result.issues().get(0).code());
        assertTrue(result.offerings().isEmpty());
    }

    @Test
    void interruptedDiscoveryStopsBeforeTheNextService() {
        var visited = new java.util.ArrayList<String>();
        var agent = new OdpAgent(directory(), origin -> {
            visited.add(origin);
            return OdpServiceClient.create(URI.create(origin), request -> {
                throw new InterruptedException("cancelled");
            });
        });
        try {
            assertThrows(IllegalStateException.class, () -> agent.searchOfferingResults(SERVICES, SEARCH, 2));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of("https://fast.example"), visited);
    }

    @Test
    void validatesEachServiceBeforeSearch() {
        List<String> dispatch = new ArrayList<>();
        var agent = new OdpAgent(
                directory(),
                origin -> OdpServiceClient.create(URI.create(origin), request -> {
                    if (request.method().equals("GET"))
                        return Responses.ok(request, refiningDocument(origin.contains("fast") ? "string" : "boolean"));
                    dispatch.add(origin);
                    return Responses.ok(request, "{\"odp_version\":\"1.0\",\"items\":[]}");
                }));
        var search = org.offeringprotocol.odp.core.OdpJson.parseOfferingSearchRequest("""
            {"odp_version":"1.0","filters":[{"id":"kind","operator":"eq","value":"red"}],"refinements":["kind"]}
            """);
        var results = agent.searchOfferingResults(SERVICES, search, 2);
        assertEquals(List.of("https://fast.example"), dispatch);
        assertTrue(results.get(0).issues().isEmpty());
        assertEquals(1, results.get(1).issues().size());
    }

    @Test
    void retryBudgetSpansDirectoryServiceInspectionAndContinuation() {
        var transport = new StubHttpClient();
        transport.throttled = true;
        List<String> calls = new ArrayList<>();
        var agent = new OdpAgent(
                DirectoryClient.create(DirectoryEnvironment.SANDBOX, transport),
                origin -> OdpServiceClient.create(URI.create(origin), request -> {
                    String path = request.uri().getPath();
                    String key = (origin.contains("fast") ? "a" : "b") + path;
                    calls.add(key);
                    if (origin.contains("fast")
                            && (path.equals("/next") || java.util.Collections.frequency(calls, key) == 1))
                        return Responses.of(request, 503, "", Map.of("Retry-After", List.of("0")));
                    if (path.equals("/.well-known/odp")) return Responses.ok(request, SEARCHING_DOCUMENT);
                    return Responses.ok(
                            request,
                            origin.contains("fast")
                                    ? "{\"odp_version\":\"1.0\",\"items\":[{\"id\":\"one\",\"name\":\"One\"}],\"next\":\"/next\"}"
                                    : "{\"odp_version\":\"1.0\",\"items\":[{\"id\":\"two\",\"name\":\"Two\"}]}");
                }));
        var result = agent.searchOfferingResults(
                SERVICES, new SearchRequests.Offerings("1.0", "plants", null, null, null, null, null, null), 3);
        assertEquals(2, transport.calls);
        assertEquals(7, calls.size(), calls.toString());
        assertEquals(1, java.util.Collections.frequency(calls, "a/next"));
        assertEquals("one", result.get(0).offerings().get(0).id());
        assertEquals(503, result.get(0).issues().get(0).responseFailure().status());
        assertEquals("two", result.get(1).offerings().get(0).id());
        assertTrue(result.get(1).issues().isEmpty());
    }

    private static DirectoryClient directory() {
        return DirectoryClient.create(DirectoryEnvironment.SANDBOX, new StubHttpClient());
    }

    private static OdpServiceClient service(String origin, String document) {
        return OdpServiceClient.create(
                URI.create(origin),
                request -> Responses.ok(
                        request,
                        request.uri().getPath().equals("/.well-known/odp")
                                ? document
                                : "{\"odp_version\":\"1.0\",\"items\":[{\"id\":\"gpu\",\"name\":\"GPU\"}]}"));
    }

    /** The directory client speaks to an {@link HttpClient}, so its answers are stubbed at that seam. */
    private static final class StubHttpClient extends HttpClient {
        private boolean throttled;
        private int calls;

        @Override
        public java.util.Optional<java.net.CookieHandler> cookieHandler() {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<java.time.Duration> connectTimeout() {
            return java.util.Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public java.util.Optional<java.net.ProxySelector> proxy() {
            return java.util.Optional.empty();
        }

        @Override
        public javax.net.ssl.SSLContext sslContext() {
            return null;
        }

        @Override
        public javax.net.ssl.SSLParameters sslParameters() {
            return new javax.net.ssl.SSLParameters();
        }

        @Override
        public java.util.Optional<java.net.Authenticator> authenticator() {
            return java.util.Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public java.util.Optional<java.util.concurrent.Executor> executor() {
            return java.util.Optional.empty();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            calls++;
            if (throttled && calls == 1)
                return (HttpResponse<T>) Responses.of(request, 429, "", Map.of("Retry-After", List.of("0")));
            return (HttpResponse<T>)
                    Responses.of(request, 200, DIRECTORY_RESULTS, Map.of("Content-Type", List.of("application/json")));
        }

        @Override
        public <T> java.util.concurrent.CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            return java.util.concurrent.CompletableFuture.completedFuture(send(request, handler));
        }

        @Override
        public <T> java.util.concurrent.CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request,
                HttpResponse.BodyHandler<T> handler,
                HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            return sendAsync(request, handler);
        }
    }
}
