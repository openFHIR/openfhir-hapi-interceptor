package com.syntaric.tenant;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import ca.uhn.fhir.rest.server.tenant.UrlBaseTenantIdentificationStrategy;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.syntaric.InterceptorProperties;
import com.syntaric.InterceptorProperties.Rule;
import com.syntaric.InterceptorProperties.Tenant;
import com.syntaric.PixManager;
import com.syntaric.hapi.FhirCreateFilter;
import com.syntaric.hapi.FhirQueryFilter;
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
import jakarta.servlet.Filter;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.AllergyIntolerance;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Storing and querying through openFHIR on a HAPI server with tenants. A stub HTTP server plays the CDRs {@code a} of
 * {@code org-a}, and {@code b} and {@code bb} of {@code org-b}. Patient 1 is in {@code org-a}, Patient 2 in
 * {@code org-b}; {@code org-x} is a partition that the interceptor isn't configured for.
 */
class TenantFiltersTest {

    private static final FhirContext FHIR = FhirContext.forR4Cached();
    private static final String PROFILE = "http://example.org/stored-in-openehr";

    private final PartitionedPatients patients = new PartitionedPatients(FHIR, "org-a", "org-b", "org-x");
    private final InterceptorProperties properties = new InterceptorProperties();
    private final RestfulServer hapi = new RestfulServer(FHIR);
    private final List<CdrEntry> registryFile = new ArrayList<>();
    /** Paths of the requests that reached a CDR. */
    private final List<String> cdrRequests = new ArrayList<>();
    private MockFilterChain chain;
    private PixManager pixManager;
    private HttpServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            cdrRequests.add(exchange.getRequestURI().getPath().replaceAll("/rest/openehr/v1", ""));
            final byte[] rows = "{\"rows\":[[{\"_type\":\"COMPOSITION\"}]]}".getBytes();
            exchange.getResponseHeaders().add("Location", "http://cdr/composition/1");
            exchange.sendResponseHeaders(200, rows.length);
            exchange.getResponseBody().write(rows);
            exchange.close();
        });
        server.start();
        for (final String id : List.of("a", "b", "bb")) {
            final CdrEntry cdr = new CdrEntry();
            cdr.setId(id);
            cdr.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/" + id + "/rest");
            registryFile.add(cdr);
        }

        hapi.setTenantIdentificationStrategy(new UrlBaseTenantIdentificationStrategy());
        tenant("org-a", "a");
        tenant("org-b", "b", "bb");
        properties.getFhirCreateFilter().setInterceptedProfiles(List.of(PROFILE));
        final Rule rule = new Rule();
        rule.setFhirQuery(Map.of("_resourceType", "AllergyIntolerance"));
        properties.getFhirQueryFilter().setRules(List.of(rule));

        patients.put("org-a", patient("1", "a"));
        patients.put("org-b", patient("2", "b", "bb"));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    // ── store ───────────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({
            "org-a, 1, , /a/ehr/ehr-a/composition",
            "org-b, 2, , /b/ehr/ehr-b/composition",
            "org-b, 2, bb, /bb/ehr/ehr-bb/composition"})
    void dataIsStoredInTheCdrOfTheTenant(final String tenant, final String patientId, final String cdr,
                                         final String stored) throws Exception {
        assertEquals(201, store("/" + tenant + "/AllergyIntolerance", patientId, cdr).getStatus());
        assertEquals(List.of(stored), cdrRequests);
        assertNull(chain.getRequest());
    }

    @Test
    void aBundlePostedToTheTenantItselfIsStoredToo() throws Exception {
        final Bundle bundle = new Bundle().setType(Bundle.BundleType.COLLECTION);
        bundle.addEntry().setResource(allergy("2"));
        assertEquals(201, post("/org-b", bundle, null).getStatus());
        assertEquals(List.of("/b/ehr/ehr-b/composition"), cdrRequests);
    }

    @ParameterizedTest
    @CsvSource({"/org-b, a", "/org-b, no-such-cdr", "/org-x, ", "/DEFAULT, ", "/_ALL, ", "'', "})
    void storingIsRefusedOutsideTheConfiguredTenants(final String tenant, final String cdr) throws Exception {
        assertEquals(400, post(tenant, allergy("2"), cdr).getStatus());
        assertEquals(List.of(), cdrRequests);
        assertNull(chain.getRequest());
    }

    @Test
    void dataForAPatientOfAnotherTenantIsNotStored() throws Exception {
        assertEquals(500, store("/org-b/AllergyIntolerance", "1", null).getStatus());
        assertEquals(List.of(), cdrRequests);
    }

    @Test
    void aCdrThatLeftTheRegistryFileIsAnErrorAndNotAFallback() throws Exception {
        store("/org-b/AllergyIntolerance", "2", null);
        cdrRequests.clear();
        registryFile.removeIf(cdr -> cdr.getId().equals("b"));
        assertEquals(500, store("/org-b/AllergyIntolerance", "2", null).getStatus());
        assertEquals(500, query("/org-b/AllergyIntolerance", "2", null).getStatus());
        assertEquals(List.of(), cdrRequests);
    }

    @ParameterizedTest
    @ValueSource(strings = {"org-b", "org-x"})
    void whatTheFiltersDontHandleReachesHapi(final String tenant) throws Exception {
        post("/" + tenant + "/AllergyIntolerance", new AllergyIntolerance(), null);
        assertNotNull(chain.getRequest());
        store("/" + tenant + "/AllergyIntolerance", "2", "fhir");
        assertNotNull(chain.getRequest());
        query("/" + tenant + "/Condition", "2", null);
        assertNotNull(chain.getRequest());
    }

    // ── query ───────────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({"org-a, 1, , a", "org-b, 2, , b", "org-b, Patient/2, bb, bb"})
    void theCdrOfTheTenantIsQueried(final String tenant, final String patient, final String cdr,
                                    final String queried) throws Exception {
        final MockHttpServletResponse response = query("/" + tenant + "/AllergyIntolerance", patient, cdr);

        assertEquals(200, response.getStatus());
        assertEquals(List.of("/" + queried + "/query/aql"), cdrRequests);
        final Bundle found = FHIR.newJsonParser().parseResource(Bundle.class, response.getContentAsString());
        final AllergyIntolerance allergy = (AllergyIntolerance) found.getEntryFirstRep().getResource();
        assertEquals("ehr-" + queried, allergy.getCode().getText());
        assertEquals("Patient/" + patient.replace("Patient/", ""), allergy.getPatient().getReference());
    }

    @ParameterizedTest
    @CsvSource({"/org-b, a, 400", "/org-x, , 400", "/DEFAULT, , 400", "/org-a, , 404"})
    void queryingIsRefusedOutsideThePatientsTenant(final String tenant, final String cdr, final int status)
            throws Exception {
        assertEquals(status, query(tenant + "/AllergyIntolerance", "2", cdr).getStatus());
        assertEquals(List.of(), cdrRequests);
        assertNull(chain.getRequest());
    }

    // ── without tenants ─────────────────────────────────────────────────────────────────────────

    /** As in 2.1.0, also when the cause has a status of its own. */
    @Test
    void withoutTenantsEveryFailureIsA500() throws Exception {
        properties.getTenants().clear();
        pixManager = new PixManager() {
            @Override
            public Optional<String> resolveEhrId(final String patientId, final CdrEntry cdr) {
                throw new ResourceNotFoundException("no such patient");
            }

            @Override
            public List<Identifier> provisionEhrs(final String patientId, final List<CdrEntry> cdrs) {
                throw new AssertionError("not reached");
            }
        };
        assertEquals(500, store("/AllergyIntolerance", "3", null).getStatus());
        assertEquals(500, query("/AllergyIntolerance", "3", null).getStatus());
        assertEquals(List.of(), cdrRequests);
    }

    // ── where the tenant is in the path ─────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({"'', /fhir", "'', ''", "/app, /r4/api"})
    void theTenantIsFoundWhereverHapiIsMapped(final String contextPath, final String servletPath) {
        final RequestTenant requestTenant = requestTenant();
        final MockHttpServletRequest request = request("GET", contextPath, servletPath, "/org-b/AllergyIntolerance");
        assertEquals("org-b", requestTenant.of(request));
    }

    @Test
    void aServerWithoutTenantsHasNoneInAnyPath() {
        properties.getTenants().clear();
        assertNull(requestTenant().of(request("GET", "", "/fhir", "/a/b/c/d/e/f/g")));
    }

    // ── fixture ─────────────────────────────────────────────────────────────────────────────────

    private void tenant(final String name, final String... cdrs) {
        final Tenant tenant = new Tenant();
        tenant.setCdrs(List.of(cdrs));
        properties.getTenants().put(name, tenant);
    }

    private static Patient patient(final String id, final String... cdrs) {
        final Patient patient = new Patient();
        patient.setId("Patient/" + id);
        for (final String cdr : cdrs) {
            patient.addIdentifier().setSystem(Constants.EHRID_SYSTEM).setValue("ehr-" + cdr)
                    .setAssigner(new Reference().setDisplay(cdr));
        }
        return patient;
    }

    private static AllergyIntolerance allergy(final String patientId) {
        final AllergyIntolerance allergy = new AllergyIntolerance();
        allergy.getMeta().addProfile(PROFILE);
        allergy.setPatient(new Reference("Patient/" + patientId));
        return allergy;
    }

    private MockHttpServletResponse store(final String path, final String patientId, final String cdr)
            throws Exception {
        return post(path, allergy(patientId), cdr);
    }

    private MockHttpServletResponse post(final String path, final IBaseResource resource, final String cdr)
            throws Exception {
        final MockHttpServletRequest request = request("POST", "", "/fhir", path);
        request.setContentType("application/fhir+json");
        request.setContent(FHIR.newJsonParser().encodeResourceToString(resource).getBytes());
        final OpenEhrCdrRegistry registry = registry();
        return run(new FhirCreateFilter(FHIR, openFhir(), registry, pixManager(registry), properties, requestTenant()),
                request, cdr);
    }

    private MockHttpServletResponse query(final String path, final String patient, final String cdr) throws Exception {
        final MockHttpServletRequest request = request("GET", "", "/fhir", path);
        request.setQueryString("patient=" + patient);
        request.setParameter("patient", patient);
        final OpenEhrCdrRegistry registry = registry();
        return run(new FhirQueryFilter(pixManager(registry), registry, openFhir(), new OpenEhrAqlUtil(), FHIR,
                properties, requestTenant()), request, cdr);
    }

    private MockHttpServletResponse run(final Filter filter, final MockHttpServletRequest request, final String cdr)
            throws Exception {
        if (cdr != null) {
            request.addHeader(OpenEhrCdrRegistry.TARGET_CDR_HEADER, cdr);
        }
        final MockHttpServletResponse response = new MockHttpServletResponse();
        chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return response;
    }

    private static MockHttpServletRequest request(final String method, final String contextPath,
                                                  final String servletPath, final String path) {
        final MockHttpServletRequest request = new MockHttpServletRequest(method, contextPath + servletPath + path);
        request.setContextPath(contextPath);
        request.setServletPath(servletPath);
        request.setPathInfo(path);
        return request;
    }

    private RequestTenant requestTenant() {
        final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerBeanDefinition("restfulServer", new RootBeanDefinition(RestfulServer.class, () -> hapi));
        return new RequestTenant(beans.getBeanProvider(RestfulServer.class), properties);
    }

    private OpenEhrCdrRegistry registry() {
        return new OpenEhrCdrRegistry(new OpenEhrCdrFileLoader(properties) {
            @Override
            public List<CdrEntry> load() {
                return List.copyOf(registryFile);
            }
        }, properties);
    }

    private PixManager pixManager(final OpenEhrCdrRegistry registry) {
        if (pixManager == null) {
            pixManager = new PixConfiguration().pixManager(properties, patients.daoRegistry(FHIR), registry, FHIR);
        }
        return pixManager;
    }

    /** Answers a query with one AllergyIntolerance that has the EHR ID as its text. */
    private static OpenFhirClient openFhir() {
        final OpenFhirProperties openFhir = new OpenFhirProperties();
        openFhir.setBaseUrl("http://openfhir.invalid");
        return new OpenFhirClient(openFhir, FHIR) {
            @Override
            public String convert(final IBaseResource resource, final String reqId) {
                return "{}";
            }

            @Override
            public ToAqlResponse getAql(final ToAqlRequest request, final String reqId) {
                return new ToAqlResponse().addAql(new ToAqlResponse.AqlResponse("SELECT c",
                        ToAqlResponse.AqlType.COMPOSITION));
            }

            @Override
            public String toFhir(final List<JsonNode> rows, final String reqId, final String templateId,
                                 final String ehrId, final String patientReference) {
                final AllergyIntolerance allergy = new AllergyIntolerance();
                allergy.getCode().setText(ehrId);
                final Bundle bundle = new Bundle();
                bundle.addEntry().setResource(allergy);
                return FHIR.newJsonParser().encodeResourceToString(bundle);
            }
        };
    }
}
