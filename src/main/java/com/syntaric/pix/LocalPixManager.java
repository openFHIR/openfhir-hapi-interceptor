package com.syntaric.pix;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.param.TokenParam;
import com.syntaric.PixManager;
import com.syntaric.openehr.Constants;
import com.syntaric.openehr.OpenEhrCdrClient;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;

import java.util.List;
import java.util.Optional;

/**
 * Keeps EHR IDs on the {@link Patient} in the local HAPI store and nowhere else: one identifier per CDR,
 * with system {@value Constants#EHRID_SYSTEM} and the CDR's id as assigner display.
 */
@Slf4j
public class LocalPixManager implements PixManager {

    private final DaoRegistry daoRegistry;
    private final String tenant;

    /** @param tenant the HAPI tenant that the patients are in, or {@code null} on a server without tenants */
    public LocalPixManager(final DaoRegistry daoRegistry, final String tenant) {
        this.daoRegistry = daoRegistry;
        this.tenant = tenant;
    }

    /**
     * @throws ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException if no patient with that ID exists
     */
    @Override
    public Optional<String> resolveEhrId(final String patientId, final CdrEntry cdr) {
        return ehrIdOf(readPatient(patientId), cdr);
    }

    @Override
    public List<Identifier> provisionEhrs(final String patientId, final List<CdrEntry> cdrs) {
        return cdrs.stream().map(cdr -> link(patientId, cdr, createEhr(cdr))).toList();
    }

    String createEhr(final CdrEntry cdr) {
        return new OpenEhrCdrClient(cdr.getBaseUrl(), cdr.getOauth2(), cdr.getBasicAuth()).createEhr();
    }

    /** Saves the EHR ID on the patient, replacing one already there for the same CDR. */
    Identifier link(final String patientId, final CdrEntry cdr, final String ehrId) {
        final Identifier identifier = new Identifier()
                .setSystem(Constants.EHRID_SYSTEM)
                .setValue(ehrId)
                .setAssigner(new Reference().setDisplay(cdr.getId()));
        final Patient patient = readPatient(patientId);
        patient.getIdentifier().removeIf(id -> isEhrIdOf(id, cdr));
        patient.addIdentifier(identifier);
        patientDao().update(patient, systemRequest());
        log.info("Patient {} linked to an EHR in CDR '{}'", patientId, cdr.getId());
        return identifier;
    }

    Patient readPatient(final String patientId) {
        return patientDao().read(new IdType("Patient", patientId), systemRequest());
    }

    /** The patients other than this one that have the EHR ID. */
    List<Patient> otherPatientsWith(final String patientId, final CdrEntry cdr, final String ehrId) {
        return patientDao().searchForResources(SearchParameterMap.newSynchronous("identifier",
                        new TokenParam(Constants.EHRID_SYSTEM, ehrId)), systemRequest()).stream()
                .filter(patient -> !patientId.equals(patient.getIdElement().getIdPart()))
                .filter(patient -> ehrIdOf(patient, cdr).filter(ehrId::equals).isPresent())
                .toList();
    }

    static Optional<String> ehrIdOf(final Patient patient, final CdrEntry cdr) {
        return patient.getIdentifier().stream()
                .filter(id -> isEhrIdOf(id, cdr))
                .map(Identifier::getValue)
                .findFirst();
    }

    private static boolean isEhrIdOf(final Identifier identifier, final CdrEntry cdr) {
        return Constants.EHRID_SYSTEM.equals(identifier.getSystem())
                && cdr.getId().equals(identifier.getAssigner().getDisplay());
    }

    /** With tenants on, HAPI refuses a system request that names none. */
    private SystemRequestDetails systemRequest() {
        final SystemRequestDetails request = new SystemRequestDetails();
        request.setTenantId(tenant);
        return request;
    }

    private IFhirResourceDao<Patient> patientDao() {
        return daoRegistry.getResourceDao(Patient.class);
    }
}
