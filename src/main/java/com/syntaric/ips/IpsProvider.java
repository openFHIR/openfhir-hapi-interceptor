package com.syntaric.ips;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.ips.generator.IIpsGeneratorSvc;
import ca.uhn.fhir.rest.annotation.IdParam;
import ca.uhn.fhir.rest.annotation.Operation;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.exceptions.NotImplementedOperationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.syntaric.InterceptorProperties;
import com.syntaric.PixManager;
import com.syntaric.openehr.OpenEhrAqlUtil;
import com.syntaric.openehr.OpenEhrCdrClient;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import com.syntaric.openfhir.OpenFhirClient;
import com.syntaric.openfhir.OpenFhirException;
import com.syntaric.openfhir.aql.ToAqlRequest;
import com.syntaric.openfhir.aql.ToAqlResponse;
import com.syntaric.tenant.RequestTenant;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.hl7.fhir.r4.model.*;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
@Slf4j
public class IpsProvider {

    private static final String X_REQ_ID_HEADER = "x-req-id";
    // the X-OpenEhrCdr value that names this FHIR server rather than an openEHR CDR
    static final String FHIR_SOURCE = "fhir";
    private static final List<String> FHIR_PATHS = List.of("/AllergyIntolerance",
                                                           "/Condition?verification-status=confirmed",
                                                           "/MedicationStatement?_include=MedicationStatement:medication",
                                                           "/MedicationRequest?_include=MedicationRequest:medication",
                                                           "/Immunization",
                                                           "/Procedure",
                                                           "/DiagnosticReport?_include=DiagnosticReport:result",
                                                           "/Observation?category=laboratory",
                                                           "/Observation?category=vital-signs",
                                                           "/DeviceUseStatement?_include=DeviceUseStatement:device",
                                                           "/Specimen");

    private final DaoRegistry daoRegistry;
    private final PixManager pixManager;
    private final OpenEhrCdrRegistry openEhrCdrRegistry;
    private final OpenFhirClient openFhirClient;
    private final OpenEhrAqlUtil openEhrAqlUtil;
    private final FhirContext fhirContext;
    private final InterceptorProperties interceptorProperties;
    // HAPI's own IPS generator; a bean only when hapi.fhir.ips_enabled is true
    private final Optional<IIpsGeneratorSvc> ipsGeneratorSvc;

    public IpsProvider(final DaoRegistry daoRegistry,
                       final PixManager pixManager,
                       final OpenEhrCdrRegistry openEhrCdrRegistry,
                       final OpenFhirClient openFhirClient,
                       final OpenEhrAqlUtil openEhrAqlUtil,
                       final FhirContext fhirContext,
                       final InterceptorProperties interceptorProperties,
                       final Optional<IIpsGeneratorSvc> ipsGeneratorSvc) {
        this.daoRegistry = daoRegistry;
        this.pixManager = pixManager;
        this.openEhrCdrRegistry = openEhrCdrRegistry;
        this.openFhirClient = openFhirClient;
        this.openEhrAqlUtil = openEhrAqlUtil;
        this.fhirContext = fhirContext;
        this.interceptorProperties = interceptorProperties;
        this.ipsGeneratorSvc = ipsGeneratorSvc;
    }

    @Operation(name = "$summary", idempotent = true, type = Patient.class)
    public Bundle patientSummary(
            @IdParam final IdType patientId,
            final RequestDetails requestDetails) {

        final String patientIdPart = patientId.getIdPart();
        final String incomingReqId = requestDetails.getHeader(X_REQ_ID_HEADER);
        final String reqId =
                (incomingReqId != null && !incomingReqId.isBlank()) ? incomingReqId : UUID.randomUUID().toString();
        log.info("$summary called for patient {}, reqId={}", patientIdPart, reqId);

        // (1) fork on cdr name: "fhir" is the data this FHIR server holds itself, summarised by HAPI's own IPS
        // generator; any other name, or none, is an openEHR CDR
        final String cdrName = requestDetails.getHeader(OpenEhrCdrRegistry.TARGET_CDR_HEADER);
        if (FHIR_SOURCE.equalsIgnoreCase(StringUtils.trim(cdrName))) {
            log.info("$summary for patient {} from this FHIR server's own data, reqId={}", patientIdPart, reqId);
            final IIpsGeneratorSvc generator = ipsGeneratorSvc.orElseThrow(() -> new NotImplementedOperationException(
                    OpenEhrCdrRegistry.TARGET_CDR_HEADER + ": " + FHIR_SOURCE + " needs HAPI's IPS generator: "
                            + "set hapi.fhir.ips_enabled=true"));
            return (Bundle) generator.generateIps(requestDetails, patientId, null);
        }

        // (2) get patient
        final String tenant = RequestTenant.of(requestDetails);
        final SystemRequestDetails patientRequest = new SystemRequestDetails();
        patientRequest.setTenantId(tenant);
        final Patient patient = daoRegistry.<Patient>getResourceDao(Patient.class).read(patientId, patientRequest);

        // (3) resolve EHR ID
        final CdrEntry cdr = openEhrCdrRegistry.resolveEntry(tenant, cdrName);
        final String ehrId = pixManager.forTenant(tenant).resolveEhrId(patientIdPart, cdr)
                .orElseThrow(() -> new IllegalStateException(
                        "No EHR ID found for patient " + patientIdPart + " on CDR '" + cdr.getId() + "'"));

        // (4) /openfhir/toaql and the CDR — one AQL configured in openFHIR for the whole summary; else, or when it
        // finds nothing, AQLs for each fhir path
        final OpenEhrCdrClient cdrClient =
                new OpenEhrCdrClient(cdr.getBaseUrl(), cdr.getOauth2(), cdr.getBasicAuth());
        final List<JsonNode> allRows = configuredSummaryRows(patientIdPart, ehrId, cdrClient, reqId)
                .orElseGet(() -> sectionRows(ehrId, cdrClient, reqId));

        if (allRows.isEmpty()) {
            log.info("No archetype rows found for patient {}, returning empty IPS bundle", patientIdPart);
            return buildEmptyBundle(patient);
        }

        // (5) $tofhir
        log.info("Sending {} archetype rows to toFhir for patient {}", allRows.size(), patientIdPart);
        final String fhirJson = openFhirClient.toFhir(allRows, reqId, interceptorProperties.getIps().getTemplateId(),
                                                      ehrId, "Patient/" + patientIdPart);

        final Bundle bundle = fhirContext.newJsonParser().parseResource(Bundle.class, fhirJson);
        injectPatient(bundle, patient);
        bundle.getEntryFirstRep().setFullUrl("urn:uuid:" + UUID.randomUUID());

        return bundle;
    }

    /**
     * The rows of the AQL openFHIR has configured for the whole summary: a context's {@code _query} whose rules
     * include {@code $summary}. Empty when openFHIR has none, or when it finds no rows (a patient without a
     * composition of the summary template), so the caller queries each IPS section instead.
     */
    Optional<List<JsonNode>> configuredSummaryRows(final String patientId,
                                                   final String ehrId,
                                                   final OpenEhrCdrClient cdrClient,
                                                   final String reqId) {
        final String templateId = interceptorProperties.getIps().getTemplateId();
        final ToAqlResponse toAqlResponse;
        try {
            toAqlResponse = openFhirClient.getAql(new ToAqlRequest(templateId, ehrId, summaryFhirPath(patientId)),
                                                  reqId);
        } catch (final OpenFhirException e) {
            // openFHIR answers "nothing configured" with no AQLs, not an error: this is a failure, and the
            // per-section queries that follow are the summary without the configured AQL
            log.warn("openFHIR /toaql for {} failed (status={}), querying each IPS section, reqId={}: {}",
                     summaryFhirPath(patientId), e.getStatusCode(), reqId, e.getMessage());
            return Optional.empty();
        }
        final String aql = configuredSummaryAql(toAqlResponse, templateId, ehrId);
        if (aql == null) {
            log.debug("No configured $summary AQL in openFHIR, querying each IPS section, reqId={}", reqId);
            return Optional.empty();
        }
        log.info("Using openFHIR's configured $summary AQL for patient {}, reqId={}", patientId, reqId);
        final List<JsonNode> rows = openEhrAqlUtil.extractArchetypeRows(cdrClient.queryAql(aql));
        if (rows.isEmpty()) {
            log.info("Configured $summary AQL found nothing for patient {}, querying each IPS section, reqId={}",
                     patientId, reqId);
            return Optional.empty();
        }
        return Optional.of(rows);
    }

    static String summaryFhirPath(final String patientId) {
        return "/Patient/" + patientId + "/$summary";
    }

    /**
     * The AQL of a configured {@code _query}, or {@code null}. openFHIR answers a matching {@code _query} as the
     * only AQL, of type COMPOSITION; AQLs it generates from the mappings come as an ENTRY AQL with its COMPOSITION
     * AQL. The AQL must be for {@code templateId}: openFHIR also answers with another context's {@code _query}.
     * And it must hold {@code ehrId}: openFHIR fills it in for {@code {{ehrid}}}, and an AQL without it would
     * query every patient's compositions.
     */
    static String configuredSummaryAql(final ToAqlResponse toAqlResponse, final String templateId,
                                       final String ehrId) {
        if (toAqlResponse == null || toAqlResponse.getAqls() == null || toAqlResponse.getAqls().size() != 1) {
            return null;
        }
        final ToAqlResponse.AqlResponse only = toAqlResponse.getAqls().get(0);
        if (only.getType() != ToAqlResponse.AqlType.COMPOSITION || StringUtils.isBlank(only.getAql())) {
            return null;
        }
        if (!normalizedTemplateId(templateId).equals(normalizedTemplateId(only.getTemplateId()))) {
            log.warn("Ignoring openFHIR's configured $summary AQL for template '{}': the IPS template is '{}'",
                     only.getTemplateId(), templateId);
            return null;
        }
        if (StringUtils.isBlank(ehrId) || !only.getAql().contains(ehrId)) {
            log.warn("Ignoring openFHIR's configured $summary AQL: it is not scoped to the patient's EHR "
                             + "(no '{{ehrid}}' in the _query?): {}", only.getAql());
            return null;
        }
        return only.getAql();
    }

    /** openFHIR's own comparison of template ids: case and spaces versus underscores do not count. */
    private static String normalizedTemplateId(final String templateId) {
        return StringUtils.defaultString(templateId).toLowerCase().replace(" ", "_");
    }

    private List<JsonNode> sectionRows(final String ehrId, final OpenEhrCdrClient cdrClient, final String reqId) {
        final List<JsonNode> allRows = new ArrayList<>();

        for (final String fhirPath : FHIR_PATHS) {
            final ToAqlRequest toAqlRequest = new ToAqlRequest(interceptorProperties.getIps().getTemplateId(), ehrId,
                                                               fhirPath);

            final ToAqlResponse toAqlResponse = openFhirClient.getAql(toAqlRequest, reqId);
            if (toAqlResponse.getAqls() == null || toAqlResponse.getAqls().isEmpty()) {
                log.debug("No AQLs returned for fhirPath={}, skipping", fhirPath);
                continue;
            }

            // trigger AQLs against CDR
            for (final ToAqlResponse.AqlResponse aqlResponse : toAqlResponse.getAqls()) {
                if (aqlResponse.getType() == ToAqlResponse.AqlType.COMPOSITION
                        && toAqlResponse.getAqls().size() > 1) {
                    continue;
                }
                final String aql = aqlResponse.getAql();
                final String openEhrResult = cdrClient.queryAql(aql);
                allRows.addAll(openEhrAqlUtil.extractArchetypeRows(openEhrResult));
            }
        }
        return allRows;
    }


    private Bundle buildEmptyBundle(final Patient patient) {
        final String patientUuid = UUID.randomUUID().toString();
        final String patientFullUrl = "urn:uuid:" + patientUuid;
        patient.setId(patientUuid);

        final Composition composition = new Composition();
        composition.setId(UUID.randomUUID().toString());
        composition.getMeta().addProfile("http://hl7.org/fhir/uv/ips/StructureDefinition/Composition-uv-ips");
        composition.setStatus(Composition.CompositionStatus.FINAL);
        composition.setType(new CodeableConcept(new Coding("http://loinc.org", "60591-5", "Patient summary Document")));
        composition.setSubject(new Reference(patientFullUrl));
        composition.setDateElement(new DateTimeType(new Date()));
        composition.addAuthor().setDisplay("openFHIR");
        composition.setTitle("Patient Summary");

        composition.addSection(emptySection("Active Problems", "http://loinc.org", "11450-4", "Problem list Reported"));
        composition.addSection(emptySection("Active Allergies and Intolerances", "http://loinc.org", "48765-2",
                                            "Allergies and Intolerances"));
        composition.addSection(
                emptySection("Active Medication List", "http://loinc.org", "10160-0", "Medication List"));

        final Bundle bundle = new Bundle();
        bundle.getMeta().addProfile("http://hl7.org/fhir/uv/ips/StructureDefinition/Bundle-uv-ips");
        bundle.setType(Bundle.BundleType.DOCUMENT);
        bundle.setTimestamp(new Date());
        bundle.setIdentifier(
                new Identifier().setSystem("urn:oid:2.16.840.1.113883.3.72").setValue(UUID.randomUUID().toString()));
        bundle.addEntry().setFullUrl("urn:uuid:" + composition.getId()).setResource(composition);
        bundle.addEntry().setFullUrl(patientFullUrl).setResource(patient);
        return bundle;
    }

    private Composition.SectionComponent emptySection(final String title,
                                                      final String system,
                                                      final String code,
                                                      final String display) {
        final Composition.SectionComponent section = new Composition.SectionComponent();
        section.setTitle(title);
        section.setCode(new CodeableConcept(new Coding(system, code, display)));
        final Narrative text = new Narrative();
        text.setStatusAsString("generated");
        text.setDivAsString("<div xmlns=\"http://www.w3.org/1999/xhtml\">" + title + "</div>");
        section.setText(text);
        section.setEmptyReason(new CodeableConcept(
                new Coding("http://terminology.hl7.org/CodeSystem/list-empty-reason", "unavailable", null)));
        return section;
    }

    private void injectPatient(final Bundle bundle, final Patient patient) {
        final String patientUuid = UUID.randomUUID().toString();
        final String patientFullUrl = "urn:uuid:" + patientUuid;
        patient.setId(patientUuid);

        // add Patient entry at position 1 (after Composition)
        final Bundle.BundleEntryComponent patientEntry = new Bundle.BundleEntryComponent();
        patientEntry.setResource(patient);
        patientEntry.setFullUrl(patientFullUrl);
        bundle.getEntry().add(1, patientEntry);

        // update subject/patient references in all clinical resources to the urn:uuid: fullUrl
        final ca.uhn.fhir.util.FhirTerser terser = fhirContext.newTerser();
        for (final Bundle.BundleEntryComponent entry : bundle.getEntry()) {
            final var resource = entry.getResource();
            if (resource == null || resource instanceof Patient) {
                continue;
            }
            com.syntaric.hapi.PatientReferenceInjector.injectPatientReference(terser, resource, patientFullUrl);
        }
    }
}
