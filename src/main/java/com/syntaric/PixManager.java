package com.syntaric;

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
     * The patient's EHR ID in the given CDR.
     *
     * <p>Empty means the patient is known to have no EHR there, and callers may create one. An
     * implementation that cannot tell must throw instead, or the patient would end up with two EHRs.
     *
     * @param patientId FHIR logical ID (e.g. {@code "123"})
     */
    Optional<String> resolveEhrId(String patientId, CdrEntry cdr);

    /**
     * Creates an EHR in each of the given CDRs and links them to the patient.
     *
     * @param patientId FHIR logical ID of the patient
     * @return one identifier per CDR, in the same order
     */
    List<Identifier> provisionEhrs(String patientId, List<CdrEntry> cdrs);

    /** Called before an update of an existing patient is committed; throwing rejects the update. */
    default void onPatientUpdated(final Patient before, final Patient after) {
    }
}
