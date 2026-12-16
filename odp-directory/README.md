# ODP Directory

The official Java client for discovering indexed Services and submitted Collections through the
canonical Directory. It does not crawl catalogs or index Offerings.

Mixed search includes native ODP Services and imported OpenAPI Services. For a result whose
`service().source().type()` is `"odp"`, an Agent can inspect its live ODP document and query its
Collections and Offerings with [`odp-agent`](../odp-agent/README.md). The Directory module does
not fetch or execute OpenAPI documents.

Directory reads retry HTTP 429 and 503 up to three times within a shared 30-second window,
including redirects. Use [ReadRetryPolicy](../odp-agent/README.md#read-retries)
to disable retries or apply a shorter deadline to a synchronous discovery operation.

## Install

Follow the canonical [installation guide](../README.md#installation), selecting `odp-directory`
and exactly one JSON provider.

Replace `odp-json-jackson2` with `odp-json-jackson3` in a Jackson 3 application. Add exactly one
provider; it is discovered automatically at runtime.

## Search Services and Collections

```java
DirectoryClient directory = DirectoryClient.create();
DirectoryModels.SearchResponse response = directory.search(
        new DirectoryModels.ResourceSearchRequest("weather forecast", null, 25, null));

for (DirectoryModels.Result result : response.items()) {
    if (result instanceof DirectoryModels.ServiceResult service) {
        System.out.printf("Service: %s (%s)%n", service.service().name(), service.service().serviceOrigin());
    } else if (result instanceof DirectoryModels.CollectionResult collection) {
        System.out.printf("Collection: %s, ID %s, through %s%n",
                collection.collection().name(), collection.collection().id(), collection.service().serviceOrigin());
    } else if (result instanceof DirectoryModels.UnknownResult unknown) {
        System.out.printf("Unsupported result type: %s%n", unknown.type());
    }
}
```

The fourth request argument is an optional list of `"service"` and/or `"collection"`; null selects
both. Explicit lists must be nonempty and distinct. Filters use the owning Service's metadata.

A Collection's identity is its owning `service().serviceId()` plus its case-sensitive
`collection().id()`. Multiple document URLs can share the same API origin. For an ODP source,
inspect that Service's live document and use `OdpServiceClient.getCollection` to retrieve current
details. An imported OpenAPI Collection is a Directory presentation group, not an ODP
`getCollection` target. `indexedAt()` on the result records Collection freshness, while
`service().indexedAt()` records the parent's freshness. `service().serviceId()` identifies the
local Directory Service.
For Service results, optional `publisher()` provides `publisherId()`, `name()`, and `websiteUrl()` for display attribution.
The website is not a discovery or execution target. Omitted or null attribution is accepted;
additional response fields are retained. Collection attribution
is its owning `service()`.

Known types are validated; a malformed item is omitted and reported in `response.issues()` with
its original index and reason. Other valid items remain available. Unknown future types retain
their wire type and full JSON in `UnknownResult.raw()`; do not treat them as Services or execute
their metadata. Additive fields are retained in `additional()` maps. Execution metadata from the
Directory is not authoritative: obtain current operation paths from the Service itself.

Mixed search returns at most 100 results (the default limit), without continuation. An absent
`next()` does not promise all matches were returned. Refine the query or filters when needed.
`continueSearch(next)` supports an opaque same-origin continuation if the server supplies one;
the SDK never invents a continuation. Each call returns one response, without automatic traversal.

Mixed facets count all matching targets, not just the returned subset: one Service and two
Collections count as three. Collection search is independent of permission to show its card on
the Directory landing page.

See the [runnable canonical discovery example](../examples/README.md#canonical-directory-discovery).

## Source documents and filters

Every known mixed result carries a `service().source()` with:

- `type()`: `"odp"`, `"openapi"`, or an unknown future format. Unknown formats remain readable;
  they do not authorize ODP calls.
- `url()`: the exact primary document URL, including its path and query. It can be on a different
  origin from `serviceOrigin()`. Use this value for document discovery rather than reconstructing
  a URL from the API origin.
- `x402Discovery()`: whether supporting fixed-path x402 discovery was detected. This is not
  proof that an endpoint accepts payment. Advertised protocol evidence remains in `protocols()`.

Imported results require a name, Service identifier, API origin, source and indexing timestamp.
Description and language can be absent; unavailable list fields are exposed as empty lists.
Imported results do not expose native ODP operations. Source fields not recognized by this SDK
are retained in `source().additional()`.

```java
DirectoryModels.ServiceFilters filters = new DirectoryModels.ServiceFilters(
        null, null, null, null, null, List.of("openapi"));
DirectoryModels.SearchResponse response = directory.search(
        new DirectoryModels.ResourceSearchRequest("weather", filters, 25, null));
List<String> names = directory.suggest("we", 10, filters);
```

The final filter argument, `sources`, accepts one or both distinct lowercase values `"odp"` and
`"openapi"`. Null omits the filter; an explicit empty list is invalid. Values are alternatives,
combined with the other filter categories using AND. Collections inherit their Service's source.
`searchServices` also accepts this filter but remains ODP-only, so an OpenAPI-only filter produces
no native Service matches. Its results do not include `source()` metadata.

## Search only Services

`searchServices` returns native ODP Services only. `DirectoryClient.create()` uses the fixed
production directory. Search accepts natural-language text, deterministic filters, or both.

```java
import java.util.List;
import org.offeringprotocol.odp.core.PaymentOption;
import org.offeringprotocol.odp.directory.DirectoryClient;
import org.offeringprotocol.odp.directory.DirectoryModels;

DirectoryClient directory = DirectoryClient.create();

DirectoryModels.ServiceFilters filters = new DirectoryModels.ServiceFilters(
        null,
        List.of("gpu", "accelerator"),
        null,
        List.of(new DirectoryModels.PaymentFilter(
                null,
                "mpp",
                List.of(PaymentOption.INFLOW, PaymentOption.SOLANA))));

DirectoryModels.SearchPage page = directory.searchServices(
        new DirectoryModels.SearchRequest("compute", filters, 25));

for (DirectoryModels.Service service : page.items()) {
    System.out.printf("%s: %s%n", service.name(), service.serviceOrigin());
}
```

Options within one payment filter are alternatives. The example matches Services that accept
either InFlow or Solana through MPP. A payment filter with no options matches any Service that
advertises that payment protocol.

The response includes structured facets for enrollment protocols, keywords, operations, payment
protocols, payment options, and trust protocols. Use them to refine a user or Agent query without
downloading a global vocabulary.

Compatible results may advertise protocol names unknown to this library. The client filters those
descriptors and preserves recognized enrollment, payment, and trust descriptors, including TAP.

## What the client checks in a native Service-only result

A directory result is a third party's description of somebody else's Service, and an Agent connects
to whatever `service_origin` names, so each result is checked before it is handed over:

- `service_origin` must be the ASCII serialization of a secure origin — `https`, a lowercase host,
  no port, path, query, fragment, or user information — naming a destination the public internet
  routes. An address in the IANA special-purpose registries is refused, including the IPv6
  transition ranges that embed an IPv4 address.
- The rest of the result is held to the shape of the Service Document it summarizes.
- `branding`, `http`, `odp_version`, `payment_origins`, and `search_capabilities` are
  removed. A directory summarizes a Service; it does not serve the Service's own document, so these
  are not passed on as though the Agent had retrieved them. Retrieve them from the Service with
  [`odp-agent`](../odp-agent/README.md).
- `mcp` metadata is preserved in `additional()` for display and inspection. Confirm connection
  details against the live Service Document before using an endpoint.

One unusable result does not discard the page it arrived on. It is dropped from `page.items()` and
reported in `page.issues()`, whose `index` is the result's position in the page as the directory
sent it:

```java
for (DirectoryModels.Issue issue : page.issues()) {
    System.out.printf("result %d was dropped: %s%n", issue.index(), issue.message());
}
```

## Continue a search

One call returns one page. When `page.next()` is non-null, submit that opaque value unchanged:

```java
while (page.next() != null) {
    page = directory.continueSearchServices(page.next());
    consume(page.items());
}
```

The client retrieves continuations with GET, keeps them on the selected canonical origin (a
written-out default port still matches), limits redirects to five, and bounds response bodies —
524,288 bytes for a success and 16,384 for an error or redirect, enforced while reading rather
than after buffering an unlimited response. Applications should impose their own total page and
item limit when following multiple pages.

## Suggestions

```java
List<String> names = directory.suggest("we", 10);
```

`suggest` matches indexed names, descriptions and keywords, and returns **names of matching
Services and Collections**, not the text that matched. Despite the `prefix` argument name,
matching uses substrings and whitespace-separated alternative terms. The server deduplicates
names and returns at most 25 (also the default). These strings are candidate queries, not resource
identifiers. They can be passed to `search`. Collection surfacing permission does not restrict them.

`suggest(prefix, limit, filters)` accepts the same `ServiceFilters` as search and sends
POST `/v1/directory/suggestions`. Filters restrict the matching Service or a Collection's
owning Service; the response remains names only. The two-argument overload omits filters.

`suggestServices` uses GET and retains Service-only keyword-prefix suggestions:

```java
List<String> suggestions = directory.suggestServices("gp", 5);
```

The prefix must contain from 1 through 128 characters; the optional limit must be from 1 through
25.

## Sandbox and HTTP policy

Select the fixed sandbox directory explicitly:

```java
DirectoryClient directory = DirectoryClient.create(DirectoryEnvironment.SANDBOX);
```

| Environment | Canonical origin                        |
| ----------- | --------------------------------------- |
| Production  | `https://directory.offeringprotocol.org` |
| Sandbox     | `https://sandbox.inflowpay.ai`            |

Callers cannot configure another directory origin. The overload accepting `HttpClient` supports
application transport policy and testing while preserving the selected canonical origin:

```java
DirectoryClient directory = DirectoryClient.create(
        DirectoryEnvironment.PRODUCTION,
        applicationHttpClient);
```

The client does not persist or cache directory responses.

## Errors

Non-success HTTP responses throw `DirectoryRequestException`, which preserves the status and
response headers. Its message describes the request that failed; it quotes the response only when
that response is a JSON error document, and then only its `detail`, `title`, or `message` member,
flattened and truncated so an error body cannot forge a log line. Invalid arguments and malformed
successful responses use `IllegalArgumentException`. Oversized successful responses throw
`OdpResponseLimitException`. Oversized HTTP errors retain their status and headers without
quoting the body. Transport, interruption and redirect failures use `IllegalStateException`.

## Related documentation

- [Agent integration](../odp-agent/README.md)
- [Core models and validation](../odp-core/README.md)
- [Maven Central artifact](https://central.sonatype.com/artifact/org.offeringprotocol/odp-directory)
