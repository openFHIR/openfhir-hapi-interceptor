package com.syntaric.tenant;

import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.RestfulServer;
import com.syntaric.InterceptorProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * Refuses to start when only one of HAPI and {@code interceptor.tenants} has tenants. One configuration for all
 * tenants would give them the same CDR, and a person in two of them the same EHR.
 *
 * <p>Runs after all beans are created: HAPI's starter turns tenants on in the {@link RestfulServer} from another bean.
 */
@Component
public class TenantModeCheck implements SmartInitializingSingleton {

    private final ObjectProvider<RestfulServer> servers;
    private final InterceptorProperties properties;

    public TenantModeCheck(final ObjectProvider<RestfulServer> servers, final InterceptorProperties properties) {
        this.servers = servers;
        this.properties = properties;
    }

    @Override
    public void afterSingletonsInstantiated() {
        final boolean configured = !properties.getTenants().isEmpty();
        servers.forEach(server -> {
            if (hasTenants(server) && !configured) {
                throw new IllegalStateException("This HAPI server has tenants, but interceptor.tenants is empty. "
                        + "Configure each tenant there with CDRs of its own: interceptor.tenants.<tenant>.cdrs");
            }
            if (!hasTenants(server) && configured) {
                throw new IllegalStateException("interceptor.tenants is configured, but this HAPI server has no "
                        + "tenants. Set hapi.fhir.partitioning.request_tenant_partitioning_mode=true, or remove "
                        + "interceptor.tenants");
            }
        });
    }

    /** {@link RestfulServer} doesn't tell, but it does find a tenant in a path if it looks for one. */
    private static boolean hasTenants(final RestfulServer server) {
        final SystemRequestDetails probe = new SystemRequestDetails();
        server.populateRequestDetailsFromRequestPath(probe, "any");
        return probe.getTenantId() != null;
    }
}
