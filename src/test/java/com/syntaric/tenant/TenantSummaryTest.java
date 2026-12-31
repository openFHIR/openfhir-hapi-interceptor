package com.syntaric.tenant;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import ca.uhn.fhir.rest.server.servlet.ServletSubRequestDetails;
import ca.uhn.fhir.rest.server.tenant.UrlBaseTenantIdentificationStrategy;
import com.syntaric.InterceptorProperties;
import com.syntaric.InterceptorProperties.Tenant;
import com.syntaric.ips.IpsProvider;
import com.syntaric.openehr.Constants;
import com.syntaric.openehr.OpenEhrAqlUtil;
import com.syntaric.openehr.OpenEhrCdrFileLoader;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import com.syntaric.openfhir.OpenFhirClient;
import com.syntaric.openfhir.OpenFhirProperties;
import com.syntaric.openfhir.aql.ToAqlRequest;
import com.syntaric.openfhir.aql.ToAqlResponse;
import com.syntaric.pix.PixConfiguration;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code $summary} from a CDR on a HAPI server with tenants. openFHIR is a stub that has no AQL for anything. */
class TenantSummaryTest {

    private static final FhirContext FHIR = FhirContext.forR4Cached();

    private final PartitionedPatients patients = new PartitionedPatients(FHIR, "org-a", "org-b");
    private final InterceptorProperties properties = new InterceptorProperties();
    private final Set<String> queriedEhrs = new HashSet<>();

    @BeforeEach
    void setUp() {
        List.of("a", "b").forEach(cdr -> {
            final Tenant tenant = new Tenant();
            tenant.setCdrs(List.of(cdr));
            properties.getTenants().put("org-" + cdr, tenant);
        });
        final Patient patient = new Patient();
        patient.setId("Patient/1");
        patient.addName().setFamily("Only in org-b");
        patient.addIdentifier().setSystem(Constants.EHRID_SYSTEM).setValue("ehr-b")
                .setAssigner(new Reference().setDisplay("b"));
        patients.put("org-b", patient);
    }

    @Test
    void withoutAHeaderTheTenantsOwnCdrIsQueried() {
        summary("org-b", null);

        assertEquals(Set.of("ehr-b"), queriedEhrs);
    }

    @Test
    void theCdrOfAnotherTenantIsRefused() {
        assertThrows(InvalidRequestException.class, () -> summary("org-b", "a"));
        assertEquals(Set.of(), queriedEhrs);
    }

    @Test
    void thePatientIsReadInTheTenantOfTheRequest() {
        final Bundle summary = summary("org-b", "b");

        assertEquals("Only in org-b", ((Patient) summary.getEntry().get(1).getResource()).getNameFirstRep().getFamily());
        assertEquals(Set.of("ehr-b"), queriedEhrs);
    }

    /** HAPI takes the tenant of a batch entry from the entry's own URL. */
    @Test
    void aBatchPostedToOneTenantCantReadTheCdrOfAnother() {
        assertThrows(InvalidRequestException.class, () -> summary(batchEntry("/org-a", "org-b")));
        assertThrows(InvalidRequestException.class, () -> summary(batchEntry("/", "org-b")));
        assertEquals(Set.of(), queriedEhrs);

        summary(batchEntry("/org-b", "org-b"));
        assertEquals(Set.of("ehr-b"), queriedEhrs);
    }

    private static ServletRequestDetails batchEntry(final String postedTo, final String tenant) {
        final RestfulServer server = new RestfulServer(FHIR);
        server.setTenantIdentificationStrategy(new UrlBaseTenantIdentificationStrategy());
        final MockHttpServletRequest http = new MockHttpServletRequest("POST", "/fhir" + postedTo);
        http.setServletPath("/fhir");
        final ServletRequestDetails batch = new ServletRequestDetails();
        batch.setServer(server);
        batch.setServletRequest(http);
        final ServletSubRequestDetails entry = new ServletSubRequestDetails(batch);
        entry.setServer(server);
        entry.setTenantId(tenant);
        return entry;
    }

    private Bundle summary(final String tenant, final String cdrHeader) {
        final SystemRequestDetails request = new SystemRequestDetails();
        request.setTenantId(tenant);
        if (cdrHeader != null) {
            request.addHeader(OpenEhrCdrRegistry.TARGET_CDR_HEADER, cdrHeader);
        }
        return summary(request);
    }

    private Bundle summary(final RequestDetails request) {
        final OpenEhrCdrRegistry registry = new OpenEhrCdrRegistry(new OpenEhrCdrFileLoader(properties) {
            @Override
            public List<CdrEntry> load() {
                return List.of(cdr("a"), cdr("b"));
            }
        }, properties);
        final OpenFhirProperties openFhir = new OpenFhirProperties();
        openFhir.setBaseUrl("http://openfhir.invalid");
        final OpenFhirClient openFhirClient = new OpenFhirClient(openFhir, FHIR) {
            @Override
            public ToAqlResponse getAql(final ToAqlRequest request, final String reqId) {
                queriedEhrs.add(request.getEhrId());
                return new ToAqlResponse();
            }
        };
        return new IpsProvider(patients.daoRegistry(FHIR),
                new PixConfiguration().pixManager(properties, patients.daoRegistry(FHIR), registry, FHIR), registry,
                openFhirClient, new OpenEhrAqlUtil(), FHIR, properties, Optional.empty())
                .patientSummary(new IdType("Patient", "1"), request);
    }

    private static CdrEntry cdr(final String id) {
        final CdrEntry entry = new CdrEntry();
        entry.setId(id);
        entry.setBaseUrl("http://" + id + ".invalid");
        return entry;
    }
}
