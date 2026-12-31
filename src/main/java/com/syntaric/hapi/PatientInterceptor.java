package com.syntaric.hapi;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Interceptor;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.exceptions.InternalErrorException;
import com.syntaric.PixManager;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Intercepts successful {@link Patient} creation, provisions a new EHR record in the
 * OpenEHR CDR, and stores the resulting EHR ID back onto the patient as an identifier
 * with system {@value com.syntaric.openehr.Constants#EHRID_SYSTEM}.
 *
 * <p>The hook fires on {@link Pointcut#STORAGE_PRECOMMIT_RESOURCE_CREATED}, which runs
 * after HAPI has persisted the resource but <em>before</em> the transaction commits.
 * If EHR provisioning fails, an {@link InternalErrorException} is thrown to abort the
 * transaction, rolling back the patient creation automatically.
 */
@Component
@Interceptor
@Slf4j
public class PatientInterceptor {

    private final OpenEhrCdrRegistry openEhrCdrRegistry;
    private final PixManager pixManager;

    public PatientInterceptor(final OpenEhrCdrRegistry openEhrCdrRegistry,
                              final PixManager pixManager) {
        this.openEhrCdrRegistry = openEhrCdrRegistry;
        this.pixManager = pixManager;
    }

    @Hook(Pointcut.STORAGE_PRESTORAGE_RESOURCE_CREATED)
    public void beforePatientCreated(final IBaseResource resource, final RequestDetails requestDetails) {
        if (resource instanceof Patient patient) {
            pixManager.forTenant(tenantOf(requestDetails)).beforePatientCreated(patient);
        }
    }

    @Hook(Pointcut.STORAGE_PRECOMMIT_RESOURCE_CREATED)
    public void onPatientCreated(final IBaseResource resource, final RequestDetails requestDetails) {
        if (!(resource instanceof Patient patient)) {
            return;
        }

        final String tenant = tenantOf(requestDetails);
        final PixManager tenantPixManager = pixManager.forTenant(tenant);
        final String patientId = patient.getIdElement().getIdPart();
        log.info("Patient {} created, provisioning EHR record", patientId);

        final String cdrHeader = requestDetails.getHeader(OpenEhrCdrRegistry.TARGET_CDR_HEADER);

        final String[] cdrNames = (cdrHeader != null && !cdrHeader.isBlank())
                ? cdrHeader.split(",")
                : new String[]{null};
        final List<CdrEntry> cdrs = Arrays.stream(cdrNames)
                .map(name -> openEhrCdrRegistry.resolveEntry(tenant, name != null ? name.trim() : null))
                .distinct()
                .toList();

        try {
            for (final Identifier ehrId : tenantPixManager.provisionEhrs(patientId, cdrs)) {
                // the response shows what was saved: an EHR ID that the patient was sent with has been replaced
                patient.getIdentifier().removeIf(id -> ehrId.getSystem().equals(id.getSystem())
                        && ehrId.getAssigner().getDisplay().equals(id.getAssigner().getDisplay()));
                patient.addIdentifier(ehrId);
            }
        } catch (final Exception e) {
            final String cdrIds = cdrs.stream().map(CdrEntry::getId).collect(Collectors.joining(", "));
            log.error("EHR provisioning failed for patient {} on CDR(s) '{}' — aborting patient creation", patientId, cdrIds, e);
            throw new InternalErrorException("Failed to provision EHR record in OpenEHR CDR(s) '" + cdrIds + "' for patient " + patientId, e);
        }
    }

    /** Keeps a central PIX manager in step with changed patient identifiers; a failure rejects the update. */
    @Hook(Pointcut.STORAGE_PRECOMMIT_RESOURCE_UPDATED)
    public void onPatientUpdated(final IBaseResource before, final IBaseResource after,
                                 final RequestDetails requestDetails) {
        if (!(after instanceof Patient patient)) {
            return;
        }
        final PixManager tenantPixManager = pixManager.forTenant(tenantOf(requestDetails));
        try {
            tenantPixManager.onPatientUpdated(before instanceof Patient previous ? previous : null, patient);
        } catch (final Exception e) {
            final String patientId = patient.getIdElement().getIdPart();
            log.error("Could not report the changed identifiers of patient {} — aborting patient update", patientId, e);
            throw new InternalErrorException("Failed to report the changed identifiers of patient " + patientId + " to the PIX manager", e);
        }
    }

    /** {@code null} on a server without tenants, and for an internal HAPI call that comes without a request. */
    private static String tenantOf(final RequestDetails requestDetails) {
        return requestDetails == null ? null : requestDetails.getTenantId();
    }
}
