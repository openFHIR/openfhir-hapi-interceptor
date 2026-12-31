package com.syntaric.pix;

import com.syntaric.InterceptorProperties;
import com.syntaric.PixManager;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One {@link PixManager} for each tenant of this HAPI server. It is none itself: a caller that doesn't say which
 * tenant a patient is in gets an error, because the same Patient id can exist in several.
 */
class TenantPixManager implements PixManager {

    private final InterceptorProperties properties;
    private final Map<String, PixManager> managers;

    TenantPixManager(final InterceptorProperties properties, final Map<String, PixManager> managers) {
        this.properties = properties;
        this.managers = managers;
    }

    @Override
    public PixManager forTenant(final String tenant) {
        properties.requireTenant(tenant);
        return managers.get(tenant);
    }

    @Override
    public Optional<String> resolveEhrId(final String patientId, final CdrEntry cdr) {
        return forTenant(null).resolveEhrId(patientId, cdr);
    }

    @Override
    public void beforePatientCreated(final Patient patient) {
        forTenant(null).beforePatientCreated(patient);
    }

    @Override
    public List<Identifier> provisionEhrs(final String patientId, final List<CdrEntry> cdrs) {
        return forTenant(null).provisionEhrs(patientId, cdrs);
    }

    @Override
    public void onPatientUpdated(final Patient before, final Patient after) {
        forTenant(null).onPatientUpdated(before, after);
    }
}
