package com.syntaric.ips;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.ips.generator.IIpsGeneratorSvc;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.param.TokenParam;
import ca.uhn.fhir.rest.server.exceptions.NotImplementedOperationException;
import com.syntaric.InterceptorProperties;
import com.syntaric.openehr.OpenEhrAqlUtil;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import org.hl7.fhir.instance.model.api.IBaseBundle;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.IdType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code X-OpenEhrCdr: fhir} asks for the summary of the data this FHIR server holds itself. The provider is built
 * without a DAO registry, PIX manager, CDR registry or openFHIR client, so touching any of them fails the test.
 */
class IpsProviderFhirSourceTest {

    private static final IdType PATIENT = new IdType("Patient", "5");

    @Test
    void fhirSummaryComesFromThisServersIpsGenerator() {
        final StubGenerator generator = new StubGenerator();
        final RequestDetails request = request("fhir");

        final Bundle summary = provider(Optional.of(generator)).patientSummary(PATIENT, request);

        assertSame(generator.answer, summary);
        assertEquals(List.of("Patient/5"), generator.patients);
        assertSame(request, generator.requests.get(0));
    }

    @Test
    void theFhirSourceNameIsCaseInsensitive() {
        final StubGenerator generator = new StubGenerator();

        provider(Optional.of(generator)).patientSummary(PATIENT, request(" FHIR "));

        assertEquals(List.of("Patient/5"), generator.patients);
    }

    @Test
    void anOpenEhrCdrOrNoHeaderStillTakesTheOpenEhrPath() {
        final StubGenerator generator = new StubGenerator();
        final IpsProvider provider = provider(Optional.of(generator));

        // the openEHR path starts by reading the patient from the (absent) DAO registry
        assertThrows(NullPointerException.class, () -> provider.patientSummary(PATIENT, request("local")));
        assertThrows(NullPointerException.class, () -> provider.patientSummary(PATIENT, new SystemRequestDetails()));
        assertEquals(List.of(), generator.patients);
    }

    @Test
    void withoutHapisIpsGeneratorTheFhirSummaryIsNotImplemented() {
        final IpsProvider provider = provider(Optional.empty());

        assertThrows(NotImplementedOperationException.class, () -> provider.patientSummary(PATIENT, request("fhir")));
    }

    private static RequestDetails request(final String cdr) {
        final SystemRequestDetails request = new SystemRequestDetails();
        request.addHeader(OpenEhrCdrRegistry.TARGET_CDR_HEADER, cdr);
        return request;
    }

    private static IpsProvider provider(final Optional<IIpsGeneratorSvc> generator) {
        return new IpsProvider(null, null, null, null, new OpenEhrAqlUtil(), FhirContext.forR4Cached(),
                               new InterceptorProperties(), generator);
    }

    private static final class StubGenerator implements IIpsGeneratorSvc {
        private final Bundle answer = new Bundle();
        private final List<String> patients = new ArrayList<>();
        private final List<RequestDetails> requests = new ArrayList<>();

        @Override
        public IBaseBundle generateIps(final RequestDetails requestDetails, final IIdType patientId,
                                       final String profile) {
            requests.add(requestDetails);
            patients.add(patientId.toUnqualifiedVersionless().getValue());
            return answer;
        }

        @Override
        public IBaseBundle generateIps(final RequestDetails requestDetails, final TokenParam patientIdentifier,
                                       final String profile) {
            throw new AssertionError("the summary is asked for by resource id, not identifier");
        }
    }
}
