package org.offeringprotocol.odp.agent;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.offeringprotocol.odp.core.OdpJson;
import org.offeringprotocol.odp.core.OdpOperation;
import org.offeringprotocol.odp.core.OdpPagination;
import org.offeringprotocol.odp.core.Offering;
import org.offeringprotocol.odp.core.SearchCatalog;
import org.offeringprotocol.odp.core.SearchRequests;
import org.offeringprotocol.odp.directory.DirectoryClient;
import org.offeringprotocol.odp.directory.DirectoryModels;
import org.offeringprotocol.odp.directory.ReadRetryPolicy;

/** Two-stage directory-to-Service Offering discovery. */
public final class OdpAgent {
    private final DirectoryClient directory;
    private final ServiceClientFactory serviceClients;

    public OdpAgent(DirectoryClient directory) {
        this(directory, origin -> OdpServiceClient.create(URI.create(origin)));
    }

    public OdpAgent(DirectoryClient directory, ServiceClientFactory serviceClients) {
        this.directory = Objects.requireNonNull(directory);
        this.serviceClients = Objects.requireNonNull(serviceClients);
    }

    public List<DiscoveryEvent> searchOfferings(String query, int maximumServices, int offeringsPerService) {
        return ReadRetryPolicy.DEFAULT.execute(() -> searchFirstPages(query, maximumServices, offeringsPerService));
    }

    private List<DiscoveryEvent> searchFirstPages(String query, int maximumServices, int offeringsPerService) {
        if (maximumServices < 1 || maximumServices > 100) {
            throw new IllegalArgumentException("maximumServices must be from 1 through 100");
        }
        if (offeringsPerService < 1 || offeringsPerService > 100) {
            throw new IllegalArgumentException("offeringsPerService must be from 1 through 100");
        }
        DirectoryModels.SearchPage services =
                directory.searchServices(new DirectoryModels.SearchRequest(query, null, maximumServices));
        List<DiscoveryEvent> events = new ArrayList<>();
        for (DirectoryModels.Service service : services.items()) {
            try {
                OdpServiceClient client = serviceClients.create(service.serviceOrigin());
                if (!client.inspection().supports(org.offeringprotocol.odp.core.OdpOperation.SEARCH_OFFERINGS)) {
                    continue;
                }
                var request = new SearchRequests.Offerings(
                        org.offeringprotocol.odp.core.Odp.VERSION,
                        query,
                        null,
                        null,
                        null,
                        null,
                        null,
                        offeringsPerService);
                for (Offering offering :
                        client.searchOfferings(request, "terse", null).items()) {
                    events.add(new OfferingEvent(service, offering));
                }
            } catch (RuntimeException exception) {
                if (Thread.currentThread().isInterrupted())
                    throw new IllegalStateException("Offering search interrupted", exception);
                var failure = SearchCapabilityResult.Issue.failure("service", "search-offerings", null, exception);
                events.add(new IssueEvent(service, failure.message(), failure.code(), failure.responseFailure()));
            }
        }
        return List.copyOf(events);
    }

    public List<ServiceOfferingResult> searchOfferingResults(
            DirectoryModels.SearchRequest services, SearchRequests.Offerings offerings, int offeringsPerService) {
        return ReadRetryPolicy.DEFAULT.execute(() -> searchGrouped(services, offerings, offeringsPerService));
    }

    private List<ServiceOfferingResult> searchGrouped(
            DirectoryModels.SearchRequest services, SearchRequests.Offerings offerings, int offeringsPerService) {
        if (offeringsPerService < 1 || offeringsPerService > 100)
            throw new IllegalArgumentException("offeringsPerService must be from 1 through 100");
        OdpJson.parseOfferingSearchRequest(OdpJson.write(Objects.requireNonNull(offerings)));
        return directory.searchServices(services).items().stream()
                .map(service -> searchService(service, offerings, offeringsPerService))
                .toList();
    }

    private ServiceOfferingResult searchService(
            DirectoryModels.Service service, SearchRequests.Offerings search, int maximum) {
        List<Offering> items = new ArrayList<>();
        List<SearchCapabilityResult.Issue> issues = new ArrayList<>();
        List<SearchCatalog.ResolvedRefinement> refinements = List.of();
        try {
            var client = serviceClients.create(service.serviceOrigin());
            if (!client.inspection().supports(OdpOperation.SEARCH_OFFERINGS)) {
                throw new IllegalArgumentException("Service does not advertise search-offerings");
            }
            var details = client.searchOfferingsDetails(search, "terse", null, issues);
            refinements = details.refinements();
            OdpPagination.iterate(
                            details.page()::asPage, next -> client.continueOfferings(next, "terse", null), maximum)
                    .forEachRemaining(items::add);
        } catch (RuntimeException exception) {
            if (Thread.currentThread().isInterrupted())
                throw new IllegalStateException("Offering search interrupted", exception);
            issues.add(SearchCapabilityResult.Issue.failure("service", "search-offerings", null, exception));
        }
        return new ServiceOfferingResult(service, items, refinements, issues);
    }

    public record ServiceOfferingResult(
            DirectoryModels.Service service,
            List<Offering> offerings,
            List<SearchCatalog.ResolvedRefinement> refinements,
            List<SearchCapabilityResult.Issue> issues) {
        public ServiceOfferingResult {
            offerings = List.copyOf(offerings);
            refinements = List.copyOf(refinements);
            issues = List.copyOf(issues);
        }
    }

    @FunctionalInterface
    public interface ServiceClientFactory {
        OdpServiceClient create(String serviceOrigin);
    }

    public sealed interface DiscoveryEvent permits OfferingEvent, IssueEvent {}

    public record OfferingEvent(DirectoryModels.Service service, Offering offering) implements DiscoveryEvent {}

    public record IssueEvent(
            DirectoryModels.Service service,
            String message,
            String code,
            SearchCapabilityResult.HttpFailure responseFailure)
            implements DiscoveryEvent {
        public IssueEvent(DirectoryModels.Service service, String message) {
            this(service, message, null, null);
        }
    }
}
