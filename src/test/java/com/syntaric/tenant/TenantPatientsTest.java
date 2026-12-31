package com.syntaric.tenant;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.exceptions.InternalErrorException;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.syntaric.InterceptorProperties;
import com.syntaric.InterceptorProperties.Pix;
import com.syntaric.InterceptorProperties.Tenant;
import com.syntaric.PixManager;
import com.syntaric.hapi.PatientInterceptor;
import com.syntaric.openehr.Constants;
import com.syntaric.openehr.OpenEhrCdrFileLoader;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import com.syntaric.pix.PixConfiguration;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Patients created and updated on a HAPI server with tenants. One stub HTTP server plays the CDRs ({@code /a},
 * {@code /b}, ...), two PIX managers ({@code /pix-1}, {@code /pix-2}) and their token endpoint.
 */
class TenantPatientsTest {

    private static final FhirContext FHIR = FhirContext.forR4Cached();
    private static final String BSN = "http://fhir.nl/fhir/NamingSystem/bsn";
    private static final String BSN_VALUE = "999990019";
    /** Followed by the tenant's name. */
    private static final String PATIENT_IDS = "http://hapi/fhir/";

    /** One ITI-104 feed that a PIX manager got. */
    private record Feed(String pixManager, String ehrId, Set<String> identifiers) {
    }

    private HttpServer server;
    private String base;
    private final List<CdrEntry> registryFile = new ArrayList<>();
    private final PartitionedPatients patients = new PartitionedPatients(FHIR, "org-a", "org-b");
    private final List<Feed> feeds = new ArrayList<>();
    private final Set<String> authorizations = new HashSet<>();
    private int ehrsCreated;

    private InterceptorProperties properties;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        List.of("a", "b", "bb", "c").forEach(id -> registryFile.add(cdr(id)));
        properties = new InterceptorProperties();
        tenant("org-a", "a");
        tenant("org-b", "b", "bb");
        tenant("DEFAULT", "c");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"org-a", "org-b", "DEFAULT"})
    void aPatientIsCreatedInItsTenant(final String tenant) {
        create(tenant, "1", null);

        assertEquals(1, ehrIds(patients.get(tenant, "1")).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"org-b", "DEFAULT"})
    void aTenantThatIsNotConfiguredIsRefused(final String tenant) {
        properties.getTenants().remove(tenant);

        final InvalidRequestException e =
                assertThrows(InvalidRequestException.class, () -> create(tenant, "1", null));

        assertTrue(e.getMessage().contains("'" + tenant + "'"), e.getMessage());
        assertEquals(0, ehrsCreated);
    }

    @Test
    void anUpdateInATenantThatIsNotConfiguredIsRefused() {
        properties.getTenants().remove("org-b");
        final Patient patient = patient("1");
        assertThrows(InvalidRequestException.class,
                () -> interceptor().onPatientUpdated(patient, patient, request("org-b", null)));
    }

    @Test
    void aRequestThatNamesNoTenantIsRefused() {
        assertThrows(InvalidRequestException.class, () -> create(null, "1", null));
        assertThrows(InvalidRequestException.class,
                () -> interceptor().onPatientUpdated(patient("1"), patient("1"), null));
        assertEquals(0, ehrsCreated);
    }

    @Test
    void aCallerThatDoesNotSayWhichTenantIsRefused() {
        final PixManager manager = pixManager(registry());
        final CdrEntry cdr = registryFile.get(0);
        assertThrows(InvalidRequestException.class, () -> manager.resolveEhrId("1", cdr));
        assertThrows(InvalidRequestException.class, () -> manager.ensureEhr("1", cdr));
        assertThrows(InvalidRequestException.class, () -> manager.provisionEhrs("1", List.of(cdr)));
        assertThrows(InvalidRequestException.class, () -> manager.beforePatientCreated(patient("1")));
        assertThrows(InvalidRequestException.class, () -> manager.onPatientUpdated(patient("1"), patient("1")));
    }

    // ── a tenant's CDRs ─────────────────────────────────────────────────────────────────────────

    @Test
    void withoutAHeaderTheTenantsFirstCdrIsUsed() {
        assertEquals(List.of("b"), cdrsOf(create("org-b", "1", null)));
        assertEquals(List.of("c"), cdrsOf(create("DEFAULT", "1", " ")));
    }

    @Test
    void everyCdrOfTheTenantCanBeNamed() {
        assertEquals(List.of("bb", "b"), cdrsOf(create("org-b", "1", "bb, b")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "b,a", "no-such-cdr", "A"})
    void aCdrOfAnotherTenantIsRefusedAndSoIsAnUnknownOne(final String header) {
        final InvalidRequestException e =
                assertThrows(InvalidRequestException.class, () -> create("org-b", "1", header));

        // a header is the client's own text
        assertFalse(e.getMessage().contains("no-such-cdr"), e.getMessage());
        assertEquals(0, ehrsCreated);
    }

    /** The registry file is read again for each request, so a CDR can be gone after the checks at startup. */
    @Test
    void aCdrThatLeftTheRegistryFileIsAnErrorAndNotAFallback() {
        pixm();
        final PatientInterceptor interceptor = interceptor();
        create(interceptor, "org-b", "1", null);
        registryFile.removeIf(cdr -> cdr.getId().equals("b"));

        final InternalErrorException e = assertThrows(InternalErrorException.class,
                () -> create(interceptor, "org-b", "2", null));
        assertTrue(e.getMessage().contains("'b'"), e.getMessage());
        assertThrows(InternalErrorException.class, () -> correctNumber(interceptor, "org-b", "1", "999990020"));
        assertEquals(1, ehrsCreated);
    }

    /** Then the PIX manager answers org-b with the EHR of org-a. At startup this is refused. */
    @Test
    void cdrsOfTwoTenantsThatGetTheSameEhrIdSystemLaterAreAnError() {
        pixm();
        final PatientInterceptor interceptor = interceptor();
        create(interceptor, "org-a", "1", null);
        create(interceptor, "org-b", "2", null);
        final int reported = feeds.size();
        registryFile.get(1).setBaseUrl(registryFile.get(0).getBaseUrl());

        for (final String tenant : List.of("org-a", "org-b")) {
            assertThrows(InternalErrorException.class, () -> create(interceptor, tenant, "3", null));
        }
        assertThrows(InternalErrorException.class, () -> correctNumber(interceptor, "org-b", "2", "999990020"));
        assertEquals(1, ehrIds(create(interceptor, "org-b", "4", "bb")).size());
        assertEquals(reported + 1, feeds.size());
    }

    @Test
    void onePersonInTwoTenantsHasTwoEhrsAndTwoPixRecords() {
        pixm();
        final PatientInterceptor interceptor = interceptor();

        final Patient inA = create(interceptor, "org-a", "1", null);
        final Patient inB = create(interceptor, "org-b", "2", null);

        assertEquals(List.of("ehr-a1"), ehrIds(inA));
        assertEquals(List.of("ehr-b2"), ehrIds(inB));
        assertEquals(Map.of(
                "ehr-a1", Set.of("ehr-a1", PATIENT_IDS + "org-a|1", BSN + "|" + BSN_VALUE),
                "ehr-b2", Set.of("ehr-b2", PATIENT_IDS + "org-b|2", BSN + "|" + BSN_VALUE)), records("pix-1"));
    }

    @Test
    void anUpdateInOneTenantReportsNothingOfAnother() {
        pixm();
        final PatientInterceptor interceptor = interceptor();
        create(interceptor, "org-a", "1", null);
        create(interceptor, "org-b", "2", "b,bb");
        final Set<String> inA = records("pix-1").get("ehr-a1");
        final int reported = feeds.size();

        correctNumber(interceptor, "org-b", "2", "999990020");

        assertEquals(List.of("ehr-b2", "ehr-bb3"),
                feeds.subList(reported, feeds.size()).stream().map(Feed::ehrId).toList());
        assertEquals(inA, records("pix-1").get("ehr-a1"));
        assertTrue(records("pix-1").get("ehr-b2").contains(BSN + "|999990020"));
    }

    // ── a tenant's PIX identity ─────────────────────────────────────────────────────────────────

    @Test
    void tenantsReportToTheirOwnPixManagerAsThemselves() {
        pixm();
        final Pix orgB = properties.getTenants().get("org-b").getPix();
        orgB.setBaseUrl(base + "/pix-2/fhir");
        properties.getPix().getOauth2().setTokenUrl(base + "/token");
        properties.getPix().getOauth2().setClientSecret("shared");
        properties.getTenants().forEach((name, tenant) -> tenant.getPix().getOauth2().setClientId(name + "-svc"));
        final PatientInterceptor interceptor = interceptor();

        create(interceptor, "org-a", "1", null);
        create(interceptor, "org-b", "1", null);

        assertEquals(Map.of("ehr-a1", Set.of("ehr-a1", PATIENT_IDS + "org-a|1", BSN + "|" + BSN_VALUE)),
                records("pix-1"));
        assertEquals(Map.of("ehr-b2", Set.of("ehr-b2", PATIENT_IDS + "org-b|1", BSN + "|" + BSN_VALUE)),
                records("pix-2"));
        assertEquals(Set.of("pix-1 Bearer token-of-org-a-svc", "pix-2 Bearer token-of-org-b-svc"), authorizations);
    }

    @Test
    void aTenantReportsTheIdentifiersThatItIsConfiguredWith() {
        pixm();
        properties.getTenants().get("org-b").getPix().setReportedIdentifierSystems(List.of());
        final PatientInterceptor interceptor = interceptor();

        create(interceptor, "org-a", "1", null);
        create(interceptor, "org-b", "1", null);

        assertEquals(Map.of(
                "ehr-a1", Set.of("ehr-a1", PATIENT_IDS + "org-a|1", BSN + "|" + BSN_VALUE),
                "ehr-b2", Set.of("ehr-b2", PATIENT_IDS + "org-b|1")), records("pix-1"));
    }

    // ── fixture ─────────────────────────────────────────────────────────────────────────────────

    private void pixm() {
        properties.getPix().setMode(Pix.Mode.PIXM);
        properties.getPix().setBaseUrl(base + "/pix-1/fhir");
        properties.getPix().setReportedIdentifierSystems(List.of(BSN));
        properties.getTenants().forEach((name, tenant) -> tenant.getPix().setPatientIdSystem(PATIENT_IDS + name));
    }

    private void tenant(final String name, final String... cdrs) {
        final Tenant tenant = new Tenant();
        tenant.setCdrs(List.of(cdrs));
        properties.getTenants().put(name, tenant);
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
        return new PixConfiguration().pixManager(properties, patients.daoRegistry(FHIR), registry, FHIR);
    }

    private PatientInterceptor interceptor() {
        final OpenEhrCdrRegistry registry = registry();
        final PatientInterceptor interceptor = new PatientInterceptor(registry, pixManager(registry));
        patients.updateHook = interceptor::onPatientUpdated;
        return interceptor;
    }

    private static Patient patient(final String id) {
        final Patient patient = new Patient();
        patient.setId("Patient/" + id);
        patient.addIdentifier().setSystem(BSN).setValue(BSN_VALUE);
        return patient;
    }

    private Patient create(final String tenant, final String patientId, final String cdrHeader) {
        return create(interceptor(), tenant, patientId, cdrHeader);
    }

    /** What HAPI does for a POST, with the hooks it calls. Returns the Patient of the response. */
    private Patient create(final PatientInterceptor interceptor, final String tenant, final String patientId,
                           final String cdrHeader) {
        final Patient patient = patient(patientId);
        final RequestDetails request = request(tenant, cdrHeader);
        interceptor.beforePatientCreated(patient, request);
        patients.put(tenant, patient);
        try {
            interceptor.onPatientCreated(patient, request);
        } catch (final RuntimeException e) {
            patients.remove(tenant, patientId);
            throw e;
        }
        return patient;
    }

    private void correctNumber(final PatientInterceptor interceptor, final String tenant, final String patientId,
                               final String number) {
        final Patient before = patients.get(tenant, patientId);
        final Patient after = before.copy();
        after.getIdentifier().stream().filter(id -> BSN.equals(id.getSystem())).forEach(id -> id.setValue(number));
        interceptor.onPatientUpdated(before, after, request(tenant, null));
        patients.put(tenant, after);
    }

    private static RequestDetails request(final String tenant, final String cdrHeader) {
        final ServletRequestDetails request = new ServletRequestDetails() {
            @Override
            public String getHeader(final String name) {
                return OpenEhrCdrRegistry.TARGET_CDR_HEADER.equals(name) ? cdrHeader : null;
            }
        };
        request.setTenantId(tenant);
        return request;
    }

    private CdrEntry cdr(final String id) {
        final CdrEntry entry = new CdrEntry();
        entry.setId(id);
        entry.setBaseUrl(base + "/" + id + "/rest");
        return entry;
    }

    private static List<String> cdrsOf(final Patient patient) {
        return patient.getIdentifier().stream().filter(id -> Constants.EHRID_SYSTEM.equals(id.getSystem()))
                .map(id -> id.getAssigner().getDisplay()).toList();
    }

    /** What a PIX manager holds: the identifiers last fed for each EHR ID. */
    private Map<String, Set<String>> records(final String pixManager) {
        final Map<String, Set<String>> records = new HashMap<>();
        feeds.stream().filter(feed -> feed.pixManager().equals(pixManager))
                .forEach(feed -> records.put(feed.ehrId(), feed.identifiers()));
        return records;
    }

    private static List<String> ehrIds(final Patient patient) {
        return patient.getIdentifier().stream().filter(id -> Constants.EHRID_SYSTEM.equals(id.getSystem()))
                .map(Identifier::getValue).toList();
    }

    private void handle(final HttpExchange exchange) throws IOException {
        final String path = exchange.getRequestURI().getPath();
        final String first = path.split("/")[1];
        final String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (first.equals("token")) {
            final String client = body.replaceAll(".*client_id=([^&]+).*", "$1");
            respond(exchange, 200, "{\"access_token\":\"token-of-" + client + "\",\"expires_in\":300}");
        } else if (first.startsWith("pix-")) {
            Optional.ofNullable(exchange.getRequestHeaders().getFirst("Authorization"))
                    .ifPresent(authorization -> authorizations.add(first + " " + authorization));
            final String query = exchange.getRequestURI().getQuery();
            if (exchange.getRequestMethod().equals("PUT")) {
                feeds.add(new Feed(first, query.substring(query.lastIndexOf('|') + 1),
                        FHIR.newJsonParser().parseResource(Patient.class, body).getIdentifier().stream()
                                .map(TenantPatientsTest::token).collect(Collectors.toSet())));
                respond(exchange, 201, "");
            } else {
                lookup(exchange, first, query.replaceAll("^sourceIdentifier=(.*)&targetSystem=.*$", "$1"),
                        query.replaceAll("^.*&targetSystem=", ""));
            }
        } else {
            exchange.getResponseHeaders().add("Location", base + path + "/ehr-" + first + ++ehrsCreated);
            respond(exchange, 201, "");
        }
    }

    /** EHR IDs are told apart by their CDR, which the stub puts in the value: {@code ehr-<cdr><number>}. */
    private static String token(final Identifier id) {
        return id.getSystem().endsWith("/openehr/ehr-id") ? id.getValue() : id.getSystem() + "|" + id.getValue();
    }

    private void lookup(final HttpExchange exchange, final String pixManager, final String source,
                        final String targetSystem) throws IOException {
        final String cdr = targetSystem.replaceAll("^.*/([^/]+)/rest/openehr/ehr-id$", "$1");
        final List<Map.Entry<String, Set<String>>> found = records(pixManager).entrySet().stream()
                .filter(record -> record.getValue().contains(source)).toList();
        if (found.isEmpty()) {
            final OperationOutcome outcome = new OperationOutcome();
            outcome.addIssue().setSeverity(OperationOutcome.IssueSeverity.ERROR)
                    .setCode(OperationOutcome.IssueType.NOTFOUND);
            respond(exchange, 404, FHIR.newJsonParser().encodeResourceToString(outcome));
            return;
        }
        final Parameters answer = new Parameters();
        found.stream().map(Map.Entry::getKey).filter(ehrId -> ehrId.matches("ehr-" + cdr + "\\d"))
                .forEach(ehrId -> answer.addParameter().setName("targetIdentifier")
                        .setValue(new Identifier().setSystem(targetSystem).setValue(ehrId)));
        respond(exchange, 200, FHIR.newJsonParser().encodeResourceToString(answer));
    }

    private static void respond(final HttpExchange exchange, final int status, final String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }
}
