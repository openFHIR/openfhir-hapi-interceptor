package com.syntaric.tenant;

import com.syntaric.InterceptorProperties;
import com.syntaric.InterceptorProperties.Pix;
import com.syntaric.InterceptorProperties.Tenant;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import org.apache.commons.lang3.StringUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Refuses an {@code interceptor.tenants} under which one tenant could reach the EHRs of another. */
public final class TenantChecks {

    private TenantChecks() {
    }

    /**
     * @param registry the CDRs in the registry file
     * @throws IllegalStateException if the server must not start with this configuration
     */
    public static void check(final InterceptorProperties properties, final List<CdrEntry> registry) {
        final boolean pixm = properties.getPix().getMode() == Pix.Mode.PIXM;
        final Map<String, String> tenantOfCdr = new HashMap<>();
        final Map<String, String> tenantOfPatientIdSystem = new HashMap<>();

        properties.getTenants().forEach((name, tenant) -> {
            final String key = "interceptor.tenants." + name;
            if (tenant.getPix().getMode() != null) {
                throw new IllegalStateException(key + ".pix.mode can't be set: interceptor.pix.mode is for all tenants");
            }
            final List<CdrEntry> cdrs = cdrs(key, tenant, registry);
            if (pixm) {
                checkPix(name, key, properties.getPix().with(tenant.getPix()), tenantOfPatientIdSystem);
            }
            for (final CdrEntry cdr : cdrs) {
                final String other = tenantOfCdr.putIfAbsent(cdr.getId(), name);
                if (other != null && !other.equals(name)) {
                    throw new IllegalStateException("CDR '" + cdr.getId() + "' is in the tenants '" + other + "' and '"
                            + name + "'. A CDR belongs to one tenant");
                }
            }
        });
        // after the loop, so that a CDR in two tenants is reported as that
        properties.getTenants().forEach((name, tenant) -> cdrs("interceptor.tenants." + name, tenant, registry)
                .forEach(cdr -> withSameEhrIdSystem(properties, registry, name, cdr).ifPresent(other -> {
                    throw new IllegalStateException("The CDRs '" + cdr.getId() + "' and '" + other.getId() + "' of two "
                            + "tenants have the same EHR ID system, so the PIX manager can't tell their EHRs apart. "
                            + "Set ehrIdSystem in the CDR registry file");
                })));
    }

    /**
     * A CDR of another tenant that has the EHR ID system of this one, in {@code pixm} mode. The PIX manager would then
     * answer a question about one tenant with an EHR of the other.
     */
    public static Optional<CdrEntry> withSameEhrIdSystem(final InterceptorProperties properties,
                                                         final List<CdrEntry> registry, final String tenant,
                                                         final CdrEntry cdr) {
        if (properties.getPix().getMode() != Pix.Mode.PIXM) {
            return Optional.empty();
        }
        final Set<String> cdrsOfOthers = properties.getTenants().entrySet().stream()
                .filter(other -> !other.getKey().equals(tenant))
                .flatMap(other -> other.getValue().getCdrs().stream())
                .collect(Collectors.toSet());
        return registry.stream()
                .filter(other -> cdrsOfOthers.contains(other.getId()))
                .filter(other -> cdr.getEhrIdSystem().equals(other.getEhrIdSystem()))
                .findFirst();
    }

    private static void checkPix(final String name, final String key, final Pix pix,
                                 final Map<String, String> tenantOfPatientIdSystem) {
        if (StringUtils.isAnyBlank(pix.getBaseUrl(), pix.getPatientIdSystem())) {
            throw new IllegalStateException("interceptor.pix.mode=pixm needs " + key + ".pix.patient-id-system, and "
                    + key + ".pix.base-url or interceptor.pix.base-url");
        }
        final String other = tenantOfPatientIdSystem.putIfAbsent(pix.getPatientIdSystem(), name);
        if (other != null) {
            throw new IllegalStateException("The tenants '" + other + "' and '" + name + "' have the same "
                    + "pix.patient-id-system. Both can have a Patient with the same id, so each needs its own");
        }
    }

    private static List<CdrEntry> cdrs(final String key, final Tenant tenant, final List<CdrEntry> registry) {
        if (tenant.getCdrs().isEmpty()) {
            throw new IllegalStateException(key + ".cdrs is empty: a tenant needs a CDR of its own");
        }
        return tenant.getCdrs().stream()
                .map(id -> registry.stream().filter(entry -> id.equals(entry.getId())).findFirst()
                        .orElseThrow(() -> new IllegalStateException(
                                key + ".cdrs names CDR '" + id + "', which is not in the CDR registry file")))
                .toList();
    }
}
