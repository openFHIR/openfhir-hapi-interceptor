package com.syntaric.hapi;

import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import com.syntaric.PixManager;
import com.syntaric.openehr.Constants;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PatientInterceptorTest {

    @Test
    void createdPatientIsReturnedWithTheNewEhrIdInsteadOfTheOneItWasSentWith() {
        final Patient patient = new Patient();
        patient.setId("Patient/123");
        patient.addIdentifier(ehrId("a", "sent-a"));
        patient.addIdentifier(ehrId("b", "sent-b"));

        final PixManager pixManager = new PixManager() {
            @Override
            public Optional<String> resolveEhrId(final String patientId, final CdrEntry cdr) {
                return Optional.empty();
            }

            @Override
            public List<Identifier> provisionEhrs(final String patientId, final List<CdrEntry> cdrs) {
                return List.of(ehrId("a", "new-a"));
            }
        };
        final OpenEhrCdrRegistry registry = new OpenEhrCdrRegistry(null) {
            @Override
            public CdrEntry resolveEntry(final String cdrId) {
                final CdrEntry cdr = new CdrEntry();
                cdr.setId("a");
                cdr.setBaseUrl("http://a");
                return cdr;
            }
        };
        new PatientInterceptor(registry, pixManager).onPatientCreated(patient, new ServletRequestDetails() {
            @Override
            public String getHeader(final String name) {
                return null;
            }
        });

        assertEquals(List.of("sent-b", "new-a"),
                patient.getIdentifier().stream().map(Identifier::getValue).toList());
    }

    private static Identifier ehrId(final String cdr, final String value) {
        return new Identifier().setSystem(Constants.EHRID_SYSTEM).setValue(value)
                .setAssigner(new Reference().setDisplay(cdr));
    }
}
