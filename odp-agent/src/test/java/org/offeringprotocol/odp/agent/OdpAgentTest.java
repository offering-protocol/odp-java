package org.offeringprotocol.odp.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
