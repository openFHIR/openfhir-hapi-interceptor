package com.syntaric.openehr;

import ca.uhn.fhir.rest.server.exceptions.InternalErrorException;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import com.syntaric.InterceptorProperties;
import com.syntaric.tenant.TenantChecks;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Resolves the CDR instance named by the
 * {@code X-OpenEhrCdr} request header.
 *
 * <p>CDR instances are loaded from a YAML file on disk on every call via
 * {@link OpenEhrCdrFileLoader} — no caching, so external changes take effect immediately.
 */
@Component
@Slf4j
public class OpenEhrCdrRegistry {

    public static final String TARGET_CDR_HEADER = "X-OpenEhrCdr";

    private final OpenEhrCdrFileLoader fileLoader;
    private final InterceptorProperties properties;

    @Autowired
    public OpenEhrCdrRegistry(final OpenEhrCdrFileLoader fileLoader, final InterceptorProperties properties) {
        this.fileLoader = fileLoader;
        this.properties = properties;
    }

    /** A registry for a server without tenants. */
    public OpenEhrCdrRegistry(final OpenEhrCdrFileLoader fileLoader) {
        this(fileLoader, new InterceptorProperties());
    }

    /**
     * The CDRs of a tenant, or all of them on a server without tenants.
     *
     * @throws InternalErrorException if the registry file no longer has one of the tenant's CDRs, or no longer tells its
     *                                EHR IDs apart from those of another tenant
     */
    public List<OpenEhrCdrFileLoader.CdrEntry> entries(final String tenant) {
        if (properties.getTenants().isEmpty()) {
            return entries();
        }
        final List<String> cdrIds = properties.requireTenant(tenant).getCdrs();
        final List<OpenEhrCdrFileLoader.CdrEntry> entries = entries();
        return cdrIds.stream().map(id -> tenantEntry(entries, id, tenant)).toList();
    }

    /**
     * The CDR that a request in a tenant is for: the one that {@code cdrId} names, or the tenant's first one if it is
     * blank. On a server without tenants, the same as {@link #resolveEntry(String)}.
     *
     * @throws InvalidRequestException if {@code cdrId} isn't a CDR of this tenant
     * @throws InternalErrorException  if the registry file no longer has the CDR, or no longer tells its EHR IDs apart
     *                                 from those of another tenant
     */
    public OpenEhrCdrFileLoader.CdrEntry resolveEntry(final String tenant, final String cdrId) {
        if (properties.getTenants().isEmpty()) {
            return resolveEntry(cdrId);
        }
        final List<String> cdrIds = properties.requireTenant(tenant).getCdrs();
        final String id = StringUtils.isBlank(cdrId) ? cdrIds.get(0) : cdrId.trim();
        if (!cdrIds.contains(id)) {
            // no fallback, and not a word on whether another tenant has that CDR
            throw new InvalidRequestException(TARGET_CDR_HEADER + " names a CDR that tenant '" + tenant
                    + "' doesn't have. It has: " + String.join(", ", cdrIds));
        }
        return tenantEntry(entries(), id, tenant);
    }

    /** The file can have changed since the checks at startup. */
    private OpenEhrCdrFileLoader.CdrEntry tenantEntry(final List<OpenEhrCdrFileLoader.CdrEntry> entries,
                                                      final String id, final String tenant) {
        final OpenEhrCdrFileLoader.CdrEntry cdr = entries.stream().filter(entry -> id.equals(entry.getId())).findFirst()
                .orElseThrow(() -> new InternalErrorException(
                        "CDR '" + id + "' of tenant '" + tenant + "' is no longer in the CDR registry file"));
        if (TenantChecks.withSameEhrIdSystem(properties, entries, tenant, cdr).isPresent()) {
            throw new InternalErrorException("CDR '" + id + "' of tenant '" + tenant + "' has the same EHR ID system as a "
                    + "CDR of another tenant in the CDR registry file");
        }
        return cdr;
    }

    /** All configured CDRs, in file order. */
    public List<OpenEhrCdrFileLoader.CdrEntry> entries() {
        return fileLoader.load();
    }

    /**
     * Returns the {@link OpenEhrCdrFileLoader.CdrEntry} for the given CDR id.
     * Falls back to the first entry when {@code cdrId} is null, blank, or unknown.
     */
    public OpenEhrCdrFileLoader.CdrEntry resolveEntry(final String cdrId) {
        final List<OpenEhrCdrFileLoader.CdrEntry> entries = fileLoader.load();

        OpenEhrCdrFileLoader.CdrEntry match = null;

        if (cdrId != null && !cdrId.isBlank()) {
            for (final OpenEhrCdrFileLoader.CdrEntry entry : entries) {
                if (cdrId.equals(entry.getId())) {
                    match = entry;
                    break;
                }
            }
            if (match == null) {
                log.warn("Unknown CDR '{}' requested via {} header; falling back to first entry",
                        cdrId, TARGET_CDR_HEADER);
            }
        } else {
            log.warn("{} header absent; falling back to first configured CDR entry", TARGET_CDR_HEADER);
        }

        if (match == null) {
            match = entries.get(0);
        }

        log.debug("Resolved CDR '{}' → {}", match.getId(), match.getBaseUrl());
        return match;
    }
}
