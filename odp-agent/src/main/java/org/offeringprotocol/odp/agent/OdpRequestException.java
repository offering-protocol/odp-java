package org.offeringprotocol.odp.agent;

import java.net.http.HttpHeaders;
import org.offeringprotocol.odp.core.ProblemDetails;

public final class OdpRequestException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    static final int MAXIMUM_PROBLEM_BYTES = 16_384;

    private final int responseStatus;
    private final transient HttpHeaders responseHeaders;
    private final transient ProblemDetails problemDetails;

    public OdpRequestException(int status, String message, HttpHeaders headers, ProblemDetails problem) {
        super(message);
        this.responseStatus = status;
        this.responseHeaders = headers;
        this.problemDetails = problem;
    }

    static OdpRequestException oversized(int status, HttpHeaders headers) {
        return new OdpRequestException(status, "ODP request failed with HTTP " + status, headers, null);
    }

    public int status() {
        return responseStatus;
    }

    public HttpHeaders headers() {
        return responseHeaders;
    }

    public ProblemDetails problem() {
        return problemDetails;
    }
}
