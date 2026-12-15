package org.offeringprotocol.odp.agent;

public record OfferingIssue(
        Scope scope, String message, String actionId, String code, SearchCapabilityResult.HttpFailure responseFailure) {
    public OfferingIssue(Scope scope, String message, String actionId) {
        this(scope, message, actionId, null, null);
    }

    public enum Scope {
        ACTION,
        ATTRIBUTE_SCHEMA,
        ATTRIBUTES
    }
}
