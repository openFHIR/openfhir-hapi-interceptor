package com.syntaric;

import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;

import java.util.List;
import java.util.Optional;

/**
 * Knows which EHR a patient has in each openEHR CDR, and creates the ones that are missing.
 * {@code interceptor.pix.mode} selects the implementation, see {@link com.syntaric.pix.PixConfiguration}.
 */
public interface PixManager {

    /**
     * The manager for the patients of one HAPI tenant. Patient ids, CDRs and the identity towards a PIX manager are
     * the tenant's own there.
     *
     * @param tenant the tenant of the request, or {@code null} on a server without tenants
     * @throws InvalidRequestException if the interceptor isn't configured for that tenant
     */
    default PixManager forTenant(final String tenant) {
        if (tenant != null) {
            throw new InvalidRequestException("This server has tenants, but interceptor.tenants is not configured");
        }
        return this;
    }

    /**
     * The patient's EHR ID in the given CDR.
     *
     * <p>Empty means the patient is known to have no EHR there, and callers may create one. An
     * implementation that cannot tell must throw instead, or the patient would end up with two EHRs.
     *
     * @param patientId FHIR logical ID (e.g. {@code "123"})
     */
    Optional<String> resolveEhrId(String patientId, CdrEntry cdr);

    /** The EHR ID of an existing patient in the given CDR, creating the EHR if there is none. */
    default String ensureEhr(final String patientId, final CdrEntry cdr) {
        return resolveEhrId(patientId, cdr).orElseGet(() -> provisionEhrs(patientId, List.of(cdr)).get(0).getValue());
    }

    /** Called before a new patient is stored, and may change it. */
    default void beforePatientCreated(final Patient patient) {
    }

    /**
     * Gives a new patient an EHR in each of the given CDRs.
     *
     * @param patientId FHIR logical ID of the patient
     * @return one identifier per CDR, in the same order
     */
    List<Identifier> provisionEhrs(String patientId, List<CdrEntry> cdrs);

    /** Called before an update of an existing patient is committed; throwing rejects the update. */
    default void onPatientUpdated(final Patient before, final Patient after) {
    }
}
