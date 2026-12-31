package com.syntaric.tenant;

import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.rest.server.exceptions.BaseServerResponseException;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import com.syntaric.InterceptorProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Finds the tenant of a request, also in a servlet filter, where HAPI hasn't parsed the request yet. */
@Component
public class RequestTenant {

    /** Looked up per request: the filters are created before HAPI's server is. */
    private final ObjectProvider<RestfulServer> servers;
    private final InterceptorProperties properties;

    public RequestTenant(final ObjectProvider<RestfulServer> servers, final InterceptorProperties properties) {
        this.servers = servers;
        this.properties = properties;
    }

    /**
     * The tenant that HAPI will find in this request, or {@code null} on a server without tenants. It is HAPI that
     * reads the path, from where its servlet is mapped.
     *
     * @throws InvalidRequestException if HAPI finds no tenant in the path
     */
    public String of(final HttpServletRequest request) {
        if (properties.getTenants().isEmpty()) {
            return null;
        }
        return tenantIn(request, servers.getObject());
    }

    /**
     * The tenant of a request that HAPI has parsed, or {@code null} if it names none. In a batch, HAPI takes the tenant
     * of an entry from the entry's own URL, whatever tenant the batch was posted to.
     *
     * @throws InvalidRequestException for an entry that names another tenant than the URL that the batch was posted to
     */
    public static String of(final RequestDetails request) {
        final String tenant = request.getTenantId();
        if (tenant != null && request instanceof ServletRequestDetails details && details.getServletRequest() != null
                && !tenant.equals(tenantIn(details.getServletRequest(), details.getServer()))) {
            throw new InvalidRequestException("An entry of a batch can't be for another tenant than the batch");
        }
        return tenant;
    }

    private static String tenantIn(final HttpServletRequest request, final RestfulServer server) {
        final ServletRequestDetails details = new ServletRequestDetails();
        details.setServer(server);
        final String path = request.getRequestURI()
                .substring(request.getContextPath().length() + request.getServletPath().length());
        server.populateRequestDetailsFromRequestPath(details, StringUtils.removeStart(path, "/"));
        return details.getTenantId();
    }

    /** The HTTP status for a request that a filter failed to handle. With tenants, a refusal keeps its own. */
    public static int statusOf(final Exception e, final InterceptorProperties properties) {
        return !properties.getTenants().isEmpty() && e instanceof BaseServerResponseException refusal
                ? refusal.getStatusCode()
                : HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
    }
}
