package org.offeringprotocol.odp.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.offeringprotocol.odp.core.OdpJson;

class SearchCapabilityTest {
    @Test
    void unsupportedDefinitionsCannotBeOverriddenByAnotherSource() {
        var service = client(
                inline("same").replace("\"string\"", "\"future\""),
                request -> Responses.ok(
                        request,
                        "{\"odp_version\":\"1.0\",\"id\":\"selected\",\"name\":\"Selected\",\"search_capabilities\":"
                                + inline("same", "other") + "}"));
        var result = service.resolveSearchCapabilities("selected", null);
        assertEquals(java.util.Set.of("other"), result.catalog().filters().keySet());
        assertEquals(2, result.issues().size());
    }

    @Test
    void unsupportedDefinitionsDoNotConsumeUsableCatalogBudget() {
        AtomicInteger calls = new AtomicInteger();
        var service = client("{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}", request -> {
            int page = calls.incrementAndGet();
            List<String> items = new ArrayList<>();
            for (int index = 0; index < 100; index++) {
                String definition = filter("f" + page + "-" + index);
                items.add(page == 11 ? definition : definition.replace("\"string\"", "\"future\""));
            }
            return Responses.ok(
                    request,
                    "{\"odp_version\":\"1.0\",\"items\":[" + String.join(",", items) + "]"
                            + (page < 11 ? ",\"next\":\"/page/" + page + "\"}" : "}"));
        });
        var result = service.resolveSearchCapabilities(null, null);
        assertEquals(100, result.catalog().filters().size());
        assertEquals(11, calls.get());
    }

    @Test
    void sourceFailuresRemainScoped() {
        for (String capabilities : List.of(
                "null",
                "{}",
                "{\"filters\":{}}",
                "{\"filters\":{\"inline\":[]}}",
                "{\"filters\":{\"linked\":{\"href\":1}}}",
                "{\"filters\":{\"inline\":[{\"id\":42}]}}")) {
            var result = client(capabilities, request -> {
                        fail("Unexpected request");
                        return null;
                    })
                    .resolveSearchCapabilities(null, null);
            assertTrue(result.catalog().filters().isEmpty());
            assertEquals(1, result.issues().size(), capabilities);
        }
        var looping = client(
                "{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}",
                request -> Responses.ok(request, "{\"odp_version\":\"1.0\",\"items\":[],\"next\":\"/filters\"}"));
        assertEquals(1, looping.resolveSearchCapabilities(null, null).issues().size());
        var nested = client(
                "{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}",
                request -> Responses.ok(request, "{\"odp_version\":\"1.0\",\"items\":[{\"odp_version\":\"1.0\"}]}"));
        assertEquals(1, nested.resolveSearchCapabilities(null, null).issues().size());
    }

    @Test
    void validSortsResolveTheirFilterReferences() {
        String capabilities = "{\"filters\":{\"inline\":[" + filter("material")
                + "]},\"sorts\":{\"inline\":[{\"id\":\"order\",\"title\":\"Order\",\"description\":\"Order\",\"keys\":[{\"filter_id\":\"material\",\"direction\":\"ascending\",\"missing\":\"last\"}]}]}}";
        var result = client(capabilities, request -> {
                    fail("Unexpected request");
                    return null;
                })
                .resolveSearchCapabilities(null, null);
        assertTrue(result.issues().isEmpty());
        assertEquals(
                "material",
                result.catalog().sorts().get("order").filters().get(0).id());
    }

    @Test
    void acceptsSixteenCompletePagesAndStopsOnBudgetOverflow() {
        AtomicInteger calls = new AtomicInteger();
        var complete = client("{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}", request -> {
            int page = calls.incrementAndGet();
            return Responses.ok(
                    request,
                    "{\"odp_version\":\"1.0\",\"items\":[" + filter("f" + page) + "]"
                            + (page < 16 ? ",\"next\":\"/page/" + page + "\"}" : "}"));
        });
        assertEquals(
                16,
                complete.resolveSearchCapabilities(null, null)
                        .catalog()
                        .filters()
                        .size());
        assertEquals(16, calls.get());
        calls.set(0);
        var oversized = client("{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}", request -> {
            int page = calls.incrementAndGet();
            List<String> items = new ArrayList<>();
            for (int index = 0; index < 100; index++) items.add(filter("f" + page + "-" + index));
            return Responses.ok(
                    request,
                    "{\"odp_version\":\"1.0\",\"items\":[" + String.join(",", items) + "],\"next\":\"/page/" + page
                            + "\"}");
        });
        var result = oversized.resolveSearchCapabilities(null, null);
        assertTrue(result.catalog().filters().isEmpty());
        assertEquals(1, result.issues().size());
        assertEquals(11, calls.get());
    }

    @Test
    void dropsDependentSortButPreservesOtherDefinitions() {
        String sort =
                "\"sorts\":{\"inline\":[{\"id\":\"order\",\"title\":\"Order\",\"description\":\"Order\",\"keys\":[{\"filter_id\":\"price\",\"direction\":\"ascending\",\"missing\":\"last\"}]}]}";
        String capabilities = inline("price", "other");
        capabilities = capabilities.substring(0, capabilities.length() - 1) + "," + sort + "}";
        var service = client(
                capabilities,
                request -> Responses.ok(
                        request,
                        "{\"odp_version\":\"1.0\",\"id\":\"selected\",\"name\":\"Selected\",\"search_capabilities\":"
                                + inline("price") + "}"));
        var result = service.resolveSearchCapabilities("selected", null);
        assertEquals(java.util.Set.of("other"), result.catalog().filters().keySet());
        assertTrue(result.catalog().sorts().isEmpty());
        assertEquals(2, result.issues().size());
    }

    @Test
    void interruptionIsNotConvertedIntoAnUnavailableSource() {
        var document = OdpJson.parseTree(Responses.SERVICE_DOCUMENT);
        document.set("search_capabilities", OdpJson.parseTree("{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}"));
        var service = OdpServiceClient.create(URI.create(ORIGIN), request -> {
            if (request.uri().getPath().equals("/.well-known/odp")) return Responses.ok(request, document.toString());
            throw new InterruptedException("Cancelled");
        });
        try {
            assertThrows(IllegalStateException.class, () -> service.resolveSearchCapabilities(null, null));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void searchDetailsKeepsOfferingsWhenARefinementGroupIsInvalid() {
        String capabilities =
                inline("one", "two").replace("\"operators\":[\"eq\"]", "\"operators\":[\"eq\"],\"refinable\":true");
        var service = client(capabilities, request -> Responses.ok(request, """
                {"odp_version":"1.0","items":[{"id":"item","name":"Item"}],"refinements":[
                {"filter_id":"one","values":[{"value":"yes","count":2}]},
                {"filter_id":"two","values":[{"value":true,"count":2}]}]}
                """));
        var request = OdpJson.parseOfferingSearchRequest(
                "{\"odp_version\":\"1.0\",\"query\":\"items\",\"refinements\":[\"one\",\"two\"]}");
        var result = service.searchOfferingsDetails(request, "terse", null);
        assertEquals(1, result.page().items().size());
        assertEquals(1, result.refinements().size());
        assertEquals("one", result.refinements().get(0).filter().id());
        assertEquals("two", result.issues().get(0).identifier());
        assertThrows(IllegalArgumentException.class, () -> service.continueOfferings("/next", "terse", null));
    }

    @Test
    void plainAndDetailedSearchShareOneLinkedCatalogPerRead() {
        for (boolean detailed : List.of(false, true)) {
            var calls = new ArrayList<String>();
            var service = client("{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}", request -> {
                calls.add(request.method());
                if (request.uri().getPath().equals("/filters")) return Responses.ok(request, """
                    {"odp_version":"1.0","items":[
                    {"id":"flag","type":"boolean","title":"Flag","description":"Flag","operators":["eq"],"refinable":true},
                    {"id":"text","type":"string","title":"Text","description":"Text","operators":["eq"],"refinable":true},
                    {"id":"missing","type":"string","title":"Missing","description":"Missing","operators":["eq"],"refinable":true}]}
                    """);
                return Responses.ok(request, """
                    {"odp_version":"1.0","items":[{"id":"plant","name":"Plant"}],"next":"/next","refinements":[
                    {"filter_id":"flag","values":[{"value":"true","count":5}]},
                    {"filter_id":"text","values":[{"value":"true","count":0,"count_relation":"lower_bound"}]}]}
                    """);
            });
            var input = search("\"refinements\":[\"flag\",\"text\",\"missing\"]");
            org.offeringprotocol.odp.core.OfferingPage page;
            if (detailed) {
                var result = service.searchOfferingsDetails(input, null, null);
                assertEquals(1, result.issues().size());
                assertEquals("flag", result.issues().get(0).identifier());
                assertEquals("string", result.refinements().get(0).filter().type());
                page = result.page();
            } else page = service.searchOfferings(input, null, null);
            assertEquals(List.of("GET", "POST"), calls);
            assertEquals("plant", page.items().get(0).id());
            assertEquals("/next", page.next());
            assertEquals(1, page.refinements().size());
            var group = page.refinements().get(0);
            assertEquals("text", group.filterId());
            var bucket = group.values().get(0);
            assertEquals("\"true\"", bucket.value().toString());
            assertEquals(0, bucket.count());
            assertEquals("lower_bound", bucket.countRelation());
        }
    }

    @Test
    void unavailableFilterAndUnrequestedGroupPreserveItems() {
        List<String> calls = new ArrayList<>();
        var service = client("{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}", request -> {
            calls.add(request.method());
            if (request.method().equals("GET"))
                return Responses.of(request, 503, "", Map.of("Retry-After", List.of("60")));
            return Responses.ok(request, """
                {"odp_version":"1.0","items":[{"id":"plant","name":"Plant"}],"refinements":[
                {"filter_id":"color","values":[{"value":"green","count":9}]}]}
                """);
        });
        var requested = search("\"refinements\":[\"color\"]");
        var details = service.searchOfferingsDetails(requested, null, null);
        assertEquals("color", details.issues().get(1).identifier());
        assertNull(details.issues().get(1).code());
        for (var page : List.of(
                details.page(),
                service.searchOfferings(requested, null, null),
                service.searchOfferings(search("\"limit\":5"), null, null))) {
            assertEquals(1, page.items().size());
            assertNull(page.refinements());
        }
        assertEquals(List.of("GET", "POST", "GET", "POST", "POST"), calls);
    }

    private static final String EMPTY_PAGE = "{\"odp_version\":\"1.0\",\"items\":[]}";
    private static final String SORT = """
        "sorts":{"inline":[{"id":"smallest","title":"Smallest","description":"Smallest","keys":[
        {"filter_id":"size","direction":"ascending","missing":"last"}]}]}
        """;

    @Test
    void directSearchValidatesConstraintsBeforeDispatch() {
        List<String> calls = new ArrayList<>();
        var service = client(inline("size").replace("]}}", "]}," + SORT + "}"), request -> {
            calls.add(request.method());
            return Responses.ok(request, EMPTY_PAGE);
        });
        for (String constraint : List.of(
                "\"filters\":[{\"id\":\"size\",\"operator\":\"eq\",\"value\":2}]",
                "\"filters\":[{\"id\":\"size\",\"operator\":\"in\",\"value\":[\"s\"]}]",
                "\"filters\":[{\"id\":\"missing\",\"operator\":\"eq\",\"value\":true}]",
                "\"sort\":\"missing\"",
                "\"refinements\":[\"size\"]",
                "\"refinements\":[\"missing\"]")) {
            var search = search(constraint);
            assertThrows(IllegalArgumentException.class, () -> service.searchOfferings(search, null, null), constraint);
        }
        assertEquals(List.of(), calls);
        service.searchOfferings(
                search("\"filters\":[{\"id\":\"size\",\"operator\":\"eq\",\"value\":\"s\"}],\"sort\":\"smallest\""),
                null,
                null);
        assertEquals(List.of("POST"), calls);
    }

    private static org.offeringprotocol.odp.core.SearchRequests.Offerings search(String fields) {
        return OdpJson.parseOfferingSearchRequest("{\"odp_version\":\"1.0\",\"query\":\"plants\"," + fields + "}");
    }

    @Test
    void unresolvedCollectionAllowsLocalSortButNeverQuarantinedSort() {
        String document = Responses.SERVICE_DOCUMENT
                .replace("{\"authentication\":\"not-required\",\"name\":\"get-collection\"},", "")
                .replace(
                        "\"http\":",
                        "\"search_capabilities\":{\"filters\":{\"linked\":{\"href\":\"/filters\"}}," + SORT
                                + "},\"http\":");
        for (boolean details : List.of(false, true)) {
            for (String sort : List.of("smallest", "local")) {
                List<String> calls = new ArrayList<>();
                var service = OdpServiceClient.create(URI.create(ORIGIN), request -> {
                    calls.add(request.method());
                    return switch (request.uri().getPath()) {
                        case "/.well-known/odp" -> Responses.ok(request, document);
                        case "/filters" -> Responses.of(request, 503, "", Map.of("Retry-After", List.of("60")));
                        default -> Responses.ok(request, EMPTY_PAGE);
                    };
                });
                var input =
                        search("\"collection_id\":\"plants\",\"include_descendants\":true,\"sort\":\"" + sort + "\"");
                Runnable dispatch = () -> {
                    if (details) service.searchOfferingsDetails(input, null, null);
                    else service.searchOfferings(input, null, null);
                };
                if (sort.equals("smallest")) {
                    assertThrows(IllegalArgumentException.class, dispatch::run);
                    assertEquals(List.of("GET", "GET"), calls);
                } else {
                    dispatch.run();
                    assertEquals(List.of("GET", "GET", "POST"), calls);
                }
            }
        }
    }

    @Test
    void failedSortSourceDoesNotHideFilterContradictions() {
        List<String> calls = new ArrayList<>();
        var service =
                client(inline("size").replace("]}}", "]},\"sorts\":{\"linked\":{\"href\":\"/sorts\"}}}"), request -> {
                    calls.add(request.method());
                    return request.method().equals("GET")
                            ? Responses.of(request, 404, "", Map.of())
                            : Responses.ok(request, EMPTY_PAGE);
                });
        var invalid = search("\"sort\":\"local\",\"filters\":[{\"id\":\"size\",\"operator\":\"eq\",\"value\":3}]");
        assertThrows(IllegalArgumentException.class, () -> service.searchOfferingsDetails(invalid, null, null));
        service.searchOfferingsDetails(search("\"sort\":\"local\""), null, null);
        assertEquals(List.of("GET", "GET", "POST"), calls);
    }

    @Test
    void partialFiltersLeaveCompleteSortChecksIntact() {
        List<String> calls = new ArrayList<>();
        var service = client("{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}", request -> {
            calls.add(request.method());
            return request.method().equals("GET")
                    ? Responses.of(request, 404, "", Map.of())
                    : Responses.ok(request, EMPTY_PAGE);
        });
        String filters = """
            {"odp_version":"1.0","filters":[{"id":"size","operator":"eq","value":3}],"refinements":["size"]
            """;
        var incompatible = OdpJson.parseOfferingSearchRequest(filters + ",\"sort\":\"missing\"}");
        assertThrows(IllegalArgumentException.class, () -> service.searchOfferings(incompatible, null, null));
        service.searchOfferings(OdpJson.parseOfferingSearchRequest(filters + "}"), null, null);
        assertEquals(List.of("GET", "GET", "POST"), calls);
    }

    @Test
    void comparesTypedValuesBeforeDispatch() {
        var calls = new AtomicInteger();
        for (String type : List.of("decimal", "date-time")) {
            var service = client(
                    inline("value").replace("\"string\"", "\"" + type + "\"").replace("[\"eq\"]", "[\"in\"]"),
                    request -> {
                        calls.incrementAndGet();
                        return Responses.ok(request, EMPTY_PAGE);
                    });
            String equivalent = type.equals("decimal")
                    ? "[\"1.0\",\"1.00\"]"
                    : "[\"2026-01-01T00:00:00Z\",\"2026-01-01T01:00:00+01:00\"]";
            String prefix = "\"filters\":[{\"id\":\"value\",\"operator\":\"in\",\"value\":";
            var input = search(prefix + equivalent + "}]");
            assertThrows(IllegalArgumentException.class, () -> service.searchOfferings(input, null, null));
            assertEquals(0, calls.get());
        }
    }

    private static final String ORIGIN = "https://plants.example";

    private static String filter(String id) {
        return "{\"id\":\"" + id
                + "\",\"title\":\"Title\",\"description\":\"Description\",\"type\":\"string\",\"operators\":[\"eq\"]}";
    }

    private static String inline(String... ids) {
        return "{\"filters\":{\"inline\":["
                + String.join(
                        ",",
                        java.util.Arrays.stream(ids)
                                .map(SearchCapabilityTest::filter)
                                .toList()) + "]}}";
    }

    private static OdpServiceClient client(
            String capabilities,
            java.util.function.Function<java.net.http.HttpRequest, java.net.http.HttpResponse<byte[]>> response) {
        var document = OdpJson.parseTree(Responses.SERVICE_DOCUMENT);
        document.set("search_capabilities", OdpJson.parseTree(capabilities));
        return OdpServiceClient.create(
                URI.create(ORIGIN),
                request -> request.uri().getPath().equals("/.well-known/odp")
                        ? Responses.ok(request, document.toString())
                        : response.apply(request));
    }

    @Test
    void mergesOnlyTheSelectedCollectionAndQuarantinesConflicts() {
        List<String> paths = new ArrayList<>();
        var service = client(inline("price", "service"), request -> {
            paths.add(request.uri().getPath());
            return Responses.ok(
                    request,
                    "{\"odp_version\":\"1.0\",\"id\":\"selected\",\"name\":\"Selected\",\"parent_ids\":[\"parent\"],\"search_capabilities\":"
                            + inline("price", "collection") + "}");
        });
        assertEquals(
                2,
                service.resolveSearchCapabilities(null, null)
                        .catalog()
                        .filters()
                        .size());
        assertTrue(paths.isEmpty());
        var result = service.resolveSearchCapabilities("selected", null);
        assertEquals(
                java.util.Set.of("service", "collection"),
                result.catalog().filters().keySet());
        assertEquals(List.of("/odp/collections/selected"), paths);
        assertEquals("price", result.issues().get(0).identifier());
    }

    @Test
    void validatesWholeLinkedSourceBeforeExposingAnything() {
        var service = client(
                "{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}",
                request -> Responses.ok(
                        request,
                        "{\"odp_version\":\"1.0\",\"items\":[" + filter("repeated") + "]"
                                + (request.uri().getPath().equals("/filters") ? ",\"next\":\"/second\"}" : "}")));
        var result = service.resolveSearchCapabilities(null, null);
        assertTrue(result.catalog().filters().isEmpty());
        assertEquals(1, result.issues().size());
    }

    @Test
    void stopsBeforeSeventeenthPageAndDoesNotCrossOrigins() {
        AtomicInteger calls = new AtomicInteger();
        var service = client("{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}", request -> {
            int page = calls.incrementAndGet();
            return Responses.ok(
                    request,
                    "{\"odp_version\":\"1.0\",\"items\":[" + filter("f" + page) + "],\"next\":\"/page/" + page + "\"}");
        });
        assertTrue(service.resolveSearchCapabilities(null, null)
                .catalog()
                .filters()
                .isEmpty());
        assertEquals(16, calls.get());
        var foreign = client("{\"filters\":{\"linked\":{\"href\":\"https://other.example/filters\"}}}", request -> {
            fail("Cross-origin request");
            return null;
        });
        assertEquals(1, foreign.resolveSearchCapabilities(null, null).issues().size());
    }

    @Test
    void retainsLiveChallengeInScopedFailure() {
        var service = client(
                "{\"filters\":{\"linked\":{\"href\":\"/filters\"}}}",
                request -> Responses.of(request, 401, "{}", Map.of("WWW-Authenticate", List.of("Bearer"))));
        var result = service.resolveSearchCapabilities(null, null);
        assertTrue(result.catalog().filters().isEmpty());
        assertEquals(401, result.issues().get(0).responseFailure().status());
        assertEquals(
                "Bearer",
                result.issues()
                        .get(0)
                        .responseFailure()
                        .headers()
                        .firstValue("WWW-Authenticate")
                        .orElseThrow());
    }

    @Test
    void isolatesMalformedAndUnknownDefinitionsDifferently() {
        var malformed = client(inline("one", "two").replace("\"type\":\"string\"", "\"type\":true"), request -> {
            fail("Unexpected request");
            return null;
        });
        assertTrue(malformed
                .resolveSearchCapabilities(null, null)
                .catalog()
                .filters()
                .isEmpty());
        var unknown =
                client(inline("one", "two").replaceFirst("\"type\":\"string\"", "\"type\":\"future\""), request -> {
                    fail("Unexpected request");
                    return null;
                });
        var result = unknown.resolveSearchCapabilities(null, null);
        assertEquals(java.util.Set.of("two"), result.catalog().filters().keySet());
        assertEquals("one", result.issues().get(0).identifier());
    }
}
