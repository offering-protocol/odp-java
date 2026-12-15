package org.offeringprotocol.odp.agent;

import java.util.List;
import org.offeringprotocol.odp.core.OdpResponseLimitException;
import org.offeringprotocol.odp.core.SearchCatalog;

public record SearchCapabilityResult(SearchCatalog catalog, List<Issue> issues) {
    public SearchCapabilityResult {
        issues = List.copyOf(issues);
    }

    public record Issue(
            String scope, String kind, String identifier, String message, HttpFailure responseFailure, String code) {
        public Issue(String scope, String kind, String identifier, String message, HttpFailure responseFailure) {
            this(scope, kind, identifier, message, responseFailure, null);
        }

        static Issue failure(String scope, String kind, String identifier, RuntimeException exception) {
            Throwable failure = exception.getCause() instanceof OdpRequestException ? exception.getCause() : exception;
            return new Issue(
                    scope,
                    kind,
                    identifier,
                    failure.getMessage(),
                    failure instanceof OdpRequestException http ? HttpFailure.from(http) : null,
                    failure instanceof OdpResponseLimitException limit ? limit.code() : null);
        }

        public Issue(String scope, String kind, String identifier, String message) {
            this(scope, kind, identifier, message, null);
        }
    }

    public record HttpFailure(
            int status, java.net.http.HttpHeaders headers, org.offeringprotocol.odp.core.ProblemDetails problem) {
        static HttpFailure from(OdpRequestException exception) {
            return new HttpFailure(exception.status(), exception.headers(), exception.problem());
        }
    }
}
