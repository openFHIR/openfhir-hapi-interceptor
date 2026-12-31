package com.syntaric.pix;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.syntaric.InterceptorProperties;
import com.syntaric.PixManager;
import com.syntaric.openehr.Constants;
import com.syntaric.openehr.OpenEhrCdrFileLoader;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.DateTimeType;
import org.hl7.fhir.r4.model.DateType;
import org.hl7.fhir.r4.model.Enumerations;
import org.hl7.fhir.r4.model.HumanName;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.StringType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One stub HTTP server plays two CDRs ({@code /a}, {@code /b}) and the PIX manager ({@code /pix}). */
class PixmPixManagerTest {

    private static final FhirContext FHIR = FhirContext.forR4Cached();
    private static final String HAPI_ID = "urn:test:hapi-patient-id";
    private static final String BSN = "http://fhir.nl/fhir/NamingSystem/bsn";
    private static final String BSN_VALUE = "999990019";

    private HttpServer server;
    private String base;

    /** The PIX manager's records: feed key to the identifiers fed under it. */
    private final Map<String, List<Identifier>> pixRecords = new HashMap<>();
    /** The Patient last fed under each key. */
    private final Map<String, Patient> feeds = new HashMap<>();
    private final List<String> authorizations = new ArrayList<>();
    private int ehrsCreated;
    /** Overrides the PIX manager's answers: status and body. */
    private Integer pixStatus;
    private String pixBody = "";
    private boolean feedDown;
    /** Feeds that contain this value are stored, but answered with an error. */
    private String unansweredFeed;
    /** The PIX manager goes down after this many feeds. */
    private int feedsLeft = Integer.MAX_VALUE;
    private boolean cdrBDown;

    private Patient stored;
    private InterceptorProperties.Pix pix;
    private CdrEntry cdrA;
    private CdrEntry cdrB;
    private PixManager manager;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        cdrA = cdr("a");
        cdrB = cdr("b");
        stored = new Patient();
        stored.setId("Patient/123");
        stored.addIdentifier().setSystem(BSN).setValue(BSN_VALUE);
        stored.addIdentifier().setSystem("urn:test:not-reported").setValue("private");

        pix = new InterceptorProperties.Pix();
        pix.setMode(InterceptorProperties.Pix.Mode.PIXM);
        pix.setBaseUrl(base + "/pix/fhir/");
        pix.setPatientIdSystem(HAPI_ID);
        pix.setReportedIdentifierSystems(List.of(BSN));
        pix.setTimeout(Duration.ofSeconds(2));
        manager = manager();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    // ── lookup ──────────────────────────────────────────────────────────────────────────────────

    @Test
    void unknownPatientHasNoEhr() {
        assertEquals(Optional.empty(), manager.resolveEhrId("123", cdrA));
    }

    @Test
    void knownPatientWithoutEhrInThisCdrHasNoEhr() {
        manager.provisionEhrs("123", List.of(cdrA));
        assertEquals(Optional.empty(), manager.resolveEhrId("123", cdrB));
    }

    @Test
    void pixManagerWinsOverTheCopyOnThePatient() {
        manager.provisionEhrs("123", List.of(cdrA));
        stored.getIdentifier().stream().filter(id -> Constants.EHRID_SYSTEM.equals(id.getSystem()))
                .forEach(id -> id.setValue("stale"));
        assertEquals(Optional.of("ehr-1"), manager.resolveEhrId("123", cdrA));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 409, 500, 503})
    void failedLookupIsNeverTakenForNoEhr(final int status) {
        pixStatus = status;
        assertThrows(PixException.class, () -> manager.resolveEhrId("123", cdrA));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<html>404 Not Found</html>",
            "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"error\",\"code\":\"processing\"}]}"})
    void notFoundFromSomethingOtherThanThePixManagerIsAnError(final String body) {
        pixStatus = 404;
        pixBody = body;
        assertThrows(PixException.class, () -> manager.resolveEhrId("123", cdrA));
    }

    @Test
    void okWithoutParametersIsAnError() {
        pixStatus = 200;
        pixBody = "<html>login</html>";
        assertThrows(PixException.class, () -> manager.resolveEhrId("123", cdrA));
    }

    @Test
    void twoEhrsInOneCdrIsAnError() {
        manager.provisionEhrs("123", List.of(cdrA));
        pixRecords.values().iterator().next()
                .add(new Identifier().setSystem(cdrA.getEhrIdSystem()).setValue("another"));
        assertThrows(PixException.class, () -> manager.resolveEhrId("123", cdrA));
    }

    @Test
    void unreachablePixManagerIsAnErrorThatNamesNoIdentifiers() {
        server.stop(0);
        final PixException e = assertThrows(PixException.class, () -> manager.resolveEhrId("123", cdrA));
        assertFalse(e.getMessage().contains("123"), e.getMessage());
    }

    // ── provisioning ────────────────────────────────────────────────────────────────────────────

    @Test
    void newEhrsAreReportedPerCdrAndCopiedToThePatient() {
        final List<Identifier> ehrIds = manager.provisionEhrs("123", List.of(cdrA, cdrB));

        assertEquals(List.of("ehr-1", "ehr-2"), ehrIds.stream().map(Identifier::getValue).toList());
        assertEquals(Map.of(
                base + "/a/rest/openehr/ehr-id|ehr-1",
                List.of(base + "/a/rest/openehr/ehr-id|ehr-1", HAPI_ID + "|123", BSN + "|" + BSN_VALUE),
                base + "/b/rest/openehr/ehr-id|ehr-2",
                List.of(base + "/b/rest/openehr/ehr-id|ehr-2", HAPI_ID + "|123", BSN + "|" + BSN_VALUE)), records());
        assertEquals(List.of("a:ehr-1", "b:ehr-2"), copies());
        assertEquals(Optional.of("ehr-2"), manager.resolveEhrId("123", cdrB));
    }

    @Test
    void configuredEhrIdSystemIsUsed() {
        cdrA.setEhrIdSystem("urn:test:cdr-a");
        manager.provisionEhrs("123", List.of(cdrA));
        assertTrue(records().containsKey("urn:test:cdr-a|ehr-1"), records().toString());
    }

    @Test
    void nothingIsReportedWhenOneCdrFails() {
        cdrBDown = true;
        assertThrows(RuntimeException.class, () -> manager.provisionEhrs("123", List.of(cdrA, cdrB)));
        assertTrue(pixRecords.isEmpty());
    }

    @Test
    void retryAfterAFailedReportReusesTheEhr() {
        feedDown = true;
        assertThrows(PixException.class, () -> manager.provisionEhrs("123", List.of(cdrA)));
        feedDown = false;

        assertEquals(Optional.empty(), manager.resolveEhrId("123", cdrA));
        assertEquals("ehr-1", manager.ensureEhr("123", cdrA));
        assertEquals(1, ehrsCreated);
        assertEquals(Optional.of("ehr-1"), manager.resolveEhrId("123", cdrA));
    }

    @Test
    void noEhrIsCreatedWhileThePixManagerIsDown() {
        pixStatus = 503;
        assertThrows(PixException.class, () -> manager.provisionEhrs("123", List.of(cdrA)));
        assertEquals(0, ehrsCreated);
        assertTrue(copies().isEmpty());
    }

    @Test
    void personRegisteredTwiceKeepsOneEhr() {
        manager.provisionEhrs("123", List.of(cdrA));
        stored.setId("Patient/456");
        stored.getIdentifier().removeIf(id -> Constants.EHRID_SYSTEM.equals(id.getSystem()));

        assertEquals("ehr-1", manager.provisionEhrs("456", List.of(cdrA)).get(0).getValue());
        assertEquals(1, ehrsCreated);
        assertEquals(List.of("a:ehr-1"), copies());
        // the second report replaced the first one's patient id; its other identifiers still lead to the EHR
        assertEquals(Optional.of("ehr-1"), manager.resolveEhrId("123", cdrA));
    }

    @Test
    void newPatientNeverGetsTheEhrOfThePatientItWasCopiedFrom() {
        manager.provisionEhrs("123", List.of(cdrA));
        // still has the EHR ID of the original
        stored.setId("Patient/456");
        stored.getIdentifier().get(0).setValue("999990020");

        assertEquals("ehr-2", manager.provisionEhrs("456", List.of(cdrA)).get(0).getValue());

        assertEquals(List.of("a:ehr-2"), copies());
        assertEquals(Optional.of("ehr-1"), manager.resolveEhrId("123", cdrA));
    }

    @Test
    void newPatientLosesEveryEhrIdItIsSentWith() {
        final Patient sent = stored.copy();
        for (final String cdr : List.of("a", "b")) {
            sent.addIdentifier().setSystem(Constants.EHRID_SYSTEM).setValue("original-" + cdr)
                    .setAssigner(new Reference().setDisplay(cdr));
        }

        manager.beforePatientCreated(sent);

        assertTrue(sent.equalsDeep(stored));
    }

    @Test
    void dataOfACopiedPatientIsNotStoredInTheEhrOfTheOriginal() {
        manager.provisionEhrs("123", List.of(cdrA, cdrB));
        stored.setId("Patient/456");
        stored.getIdentifier().get(0).setValue("999990020");
        // still has the original's EHR ID for b, like a copy from before EHR IDs were removed at creation
        manager.provisionEhrs("456", List.of(cdrA));
        final Map<String, List<String>> reported = records();

        assertThrows(PixException.class, () -> manager.ensureEhr("456", cdrB));

        assertEquals(reported, records());
        assertEquals(3, ehrsCreated);
    }

    // ── updates ─────────────────────────────────────────────────────────────────────────────────

    @Test
    void correctedIdentifierIsReportedForEveryEhr() {
        manager.provisionEhrs("123", List.of(cdrA, cdrB));
        final Patient after = stored.copy();
        after.getIdentifier().get(0).setValue("999990020");

        manager.onPatientUpdated(stored, after);

        assertEquals(2, records().size());
        records().values().forEach(ids -> assertTrue(ids.contains(BSN + "|999990020"), ids.toString()));
    }

    @Test
    void patientIsFoundByTheCorrectedIdentifierOnly() {
        manager.provisionEhrs("123", List.of(cdrA, cdrB));
        final Patient after = stored.copy();
        after.getIdentifier().get(0).setValue("999990020");

        manager.onPatientUpdated(stored, after);
        stored = after;

        assertEquals(Optional.of("ehr-1"), manager.resolveEhrId("123", cdrA));
        assertEquals(Optional.of("ehr-2"), manager.resolveEhrId("123", cdrB));
        assertFalse(records().toString().contains(BSN_VALUE), records().toString());
    }

    @Test
    void failedReportRestoresTheOldIdentifiersOfEveryEhr() {
        manager.provisionEhrs("123", List.of(cdrA, cdrB));
        final Map<String, List<String>> reported = records();
        final Patient after = stored.copy();
        after.getIdentifier().get(0).setValue("999990020");
        unansweredFeed = "ehr-2";

        assertThrows(PixException.class, () -> manager.onPatientUpdated(stored, after));

        assertEquals(reported, records());
        assertEquals(Optional.of("ehr-1"), manager.resolveEhrId("123", cdrA));
    }

    @Test
    void theFirstFailureIsReportedWhenTheOldIdentifiersCannotBeRestored() {
        manager.provisionEhrs("123", List.of(cdrA, cdrB));
        final Patient after = stored.copy();
        after.getIdentifier().get(0).setValue("999990020");
        feedsLeft = 1;

        final PixException e = assertThrows(PixException.class, () -> manager.onPatientUpdated(stored, after));

        assertEquals("PIX manager feed failed with status 503", e.getMessage());
        assertEquals(2, e.getSuppressed().length);
    }

    @Test
    void updateThatChangesNothingReportedNeedsNoPixManager() {
        nameAnna();
        final Patient after = stored.copy();
        after.addAddress().setCity("Changed");
        after.addIdentifier().setSystem("urn:test:not-reported").setValue("other");
        pixStatus = 503;
        assertDoesNotThrow(() -> manager.onPatientUpdated(stored, after));
    }

    @Test
    void changedIdentifierIsNotLostWhenThePixManagerIsDown() {
        manager.provisionEhrs("123", List.of(cdrA));
        final Patient after = stored.copy();
        after.getIdentifier().get(0).setValue("999990020");
        pixStatus = 503;
        assertThrows(PixException.class, () -> manager.onPatientUpdated(stored, after));
    }

    // ── names, birth date and gender ────────────────────────────────────────────────────────────

    @Test
    void namesBirthDateAndGenderAreReportedAsTheyAreAndNothingElse() {
        nameAnna();

        manager.provisionEhrs("123", List.of(cdrA));

        final Patient expected = new Patient();
        expected.setName(stored.getName());
        expected.setBirthDateElement(stored.getBirthDateElement());
        expected.setGenderElement(stored.getGenderElement());
        assertEquals(json(expected), json(demographics("ehr-1")));
    }

    @Test
    void withoutDemographicsTheNameIsMasked() {
        nameAnna();
        pix.setReportDemographics(false);

        manager.provisionEhrs("123", List.of(cdrA));

        assertEquals("{\"resourceType\":\"Patient\",\"name\":[" + absent("masked") + "]}", json(demographics("ehr-1")));
    }

    /** PIXm requires a name, or the reason why there is none. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPatientWithoutANameIsReportedWithAnUnknownOne(final boolean reportDemographics) {
        stored.setBirthDateElement(new DateType("1970-05"));
        pix.setReportDemographics(reportDemographics);

        manager.provisionEhrs("123", List.of(cdrA));

        assertEquals("{\"resourceType\":\"Patient\",\"name\":[" + absent("unknown") + "]"
                + (reportDemographics ? ",\"birthDate\":\"1970-05\"}" : "}"), json(demographics("ehr-1")));
    }

    static Stream<Consumer<Patient>> demographicChanges() {
        return Stream.of(
                patient -> patient.getNameFirstRep().setFamily("Changed"),
                patient -> patient.setName(null),
                patient -> patient.setBirthDateElement(new DateType("1970-05-02")),
                // the same day to HAPI, which compares dates without their precision
                patient -> patient.getBirthDateElement().setValueAsString("1970-05"),
                patient -> patient.setBirthDate(null),
                patient -> patient.setGender(Enumerations.AdministrativeGender.OTHER));
    }

    @ParameterizedTest
    @MethodSource("demographicChanges")
    void changedDemographicsAreReportedForEveryEhr(final Consumer<Patient> change) {
        nameAnna();
        manager.provisionEhrs("123", List.of(cdrA, cdrB));
        final Map<String, List<String>> identifiers = records();
        final Patient after = stored.copy();
        change.accept(after);

        manager.onPatientUpdated(stored, after);

        final String reported = json(demographics("ehr-1"));
        assertEquals(reported, json(demographics("ehr-2")));
        assertEquals(after.hasName() ? after.getNameFirstRep().getFamily() : null,
                demographics("ehr-1").getNameFirstRep().getFamily());
        assertEquals(after.getBirthDateElement().asStringValue(),
                demographics("ehr-1").getBirthDateElement().asStringValue());
        assertEquals(after.getGender(), demographics("ehr-1").getGender());
        assertEquals(identifiers, records());
    }

    @ParameterizedTest
    @MethodSource("demographicChanges")
    void withoutDemographicsAChangeOfThemNeedsNoPixManager(final Consumer<Patient> change) {
        nameAnna();
        stored.addName().setText("Anna");
        pix.setReportDemographics(false);
        final Patient after = stored.copy();
        change.accept(after);
        if (!after.hasName()) {
            after.addName().setText("Anna");
        }
        pixStatus = 503;
        assertDoesNotThrow(() -> manager.onPatientUpdated(stored, after));
    }

    @Test
    void failedReportOfANameRestoresTheOldOneAndTellsNeither() {
        nameAnna();
        manager.provisionEhrs("123", List.of(cdrA, cdrB));
        final String reported = json(demographics("ehr-1"));
        final Patient after = stored.copy();
        after.getNameFirstRep().setFamily("Changed");
        unansweredFeed = "ehr-2";

        final PixException e = assertThrows(PixException.class, () -> manager.onPatientUpdated(stored, after));

        assertEquals(reported, json(demographics("ehr-1")));
        assertEquals(reported, json(demographics("ehr-2")));
        final StringWriter trace = new StringWriter();
        e.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().matches("(?s).*(Testpatient|Changed|1970).*"), trace.toString());
    }

    private void nameAnna() {
        stored.addName().setFamily("Testpatient").addGiven("Anna").addGiven("Maria").addPrefix("dr.");
        stored.addName().setUse(HumanName.NameUse.OLD).setText("Anna Voorbeeld")
                .addExtension("urn:test:name-extension", new StringType("kept"));
        stored.setBirthDateElement(new DateType("1970-05-01"));
        stored.getBirthDateElement().addExtension("http://hl7.org/fhir/StructureDefinition/patient-birthTime",
                new DateTimeType("1970-05-01T10:00:00+01:00"));
        stored.setGender(Enumerations.AdministrativeGender.FEMALE);
        stored.addAddress().setCity("not reported");
        stored.addTelecom().setValue("not reported");
        stored.setActive(true);
    }

    /** What was last fed for an EHR, without the identifiers. */
    private Patient demographics(final String ehrId) {
        final Patient fed = feeds.entrySet().stream().filter(feed -> feed.getKey().endsWith("|" + ehrId))
                .map(Map.Entry::getValue).findFirst().orElseThrow().copy();
        return fed.setIdentifier(null);
    }

    private static String json(final Patient patient) {
        return FHIR.newJsonParser().encodeResourceToString(patient);
    }

    private static String absent(final String reason) {
        return "{\"extension\":[{\"url\":\"http://hl7.org/fhir/StructureDefinition/data-absent-reason\","
                + "\"valueCode\":\"" + reason + "\"}]}";
    }

    // ── configuration ───────────────────────────────────────────────────────────────────────────

    @Test
    void sendsAClientCredentialsTokenWhenConfigured() {
        pix.getOauth2().setTokenUrl(base + "/token");
        pix.getOauth2().setClientId("hapi");
        pix.getOauth2().setClientSecret("secret");
        manager().resolveEhrId("123", cdrA);
        assertEquals(Set.of("Bearer t0ken"), Set.copyOf(authorizations));
    }

    @Test
    void localModeIsTheDefaultAndNeverCallsAPixManager() {
        pix.setMode(new InterceptorProperties.Pix().getMode());
        final PixManager local = manager();
        assertInstanceOf(LocalPixManager.class, local);

        assertEquals(Optional.empty(), local.resolveEhrId("123", cdrA));
        local.provisionEhrs("123", List.of(cdrA, cdrB));
        assertEquals(Optional.of("ehr-2"), local.resolveEhrId("123", cdrB));
        assertEquals(List.of("a:ehr-1", "b:ehr-2"), copies());
        assertTrue(pixRecords.isEmpty());
    }

    @Test
    void pixmModeRefusesToStartWithoutItsSettings() {
        pix.setPatientIdSystem(" ");
        assertThrows(IllegalStateException.class, this::manager);
    }

    // ── fixture ─────────────────────────────────────────────────────────────────────────────────

    private CdrEntry cdr(final String id) {
        final CdrEntry entry = new CdrEntry();
        entry.setId(id);
        entry.setBaseUrl(base + "/" + id + "/rest");
        return entry;
    }

    private PixManager manager() {
        final InterceptorProperties properties = new InterceptorProperties();
        properties.setPix(pix);
        final OpenEhrCdrRegistry registry = new OpenEhrCdrRegistry(new OpenEhrCdrFileLoader(properties) {
            @Override
            public List<CdrEntry> load() {
                return List.of(cdrA, cdrB);
            }
        });
        return new PixConfiguration().pixManager(properties, daoRegistry(), registry, FHIR);
    }

    /** A Patient DAO that holds one patient. */
    @SuppressWarnings("unchecked")
    private DaoRegistry daoRegistry() {
        final IFhirResourceDao<Patient> dao = (IFhirResourceDao<Patient>) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{IFhirResourceDao.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "read":
                            return stored.copy();
                        case "update":
                            stored = ((Patient) args[0]).copy();
                            return null;
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
        return new DaoRegistry(FHIR) {
            @Override
            public <R extends IBaseResource> IFhirResourceDao<R> getResourceDao(final Class<R> type) {
                return (IFhirResourceDao<R>) dao;
            }
        };
    }

    private Map<String, List<String>> records() {
        return pixRecords.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                e -> e.getValue().stream().map(id -> id.getSystem() + "|" + id.getValue()).toList()));
    }

    private List<String> copies() {
        return stored.getIdentifier().stream().filter(id -> Constants.EHRID_SYSTEM.equals(id.getSystem()))
                .map(id -> id.getAssigner().getDisplay() + ":" + id.getValue()).toList();
    }

    private void handle(final HttpExchange exchange) throws IOException {
        final String path = exchange.getRequestURI().getPath();
        final String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (path.equals("/token")) {
            respond(exchange, 200, "{\"access_token\":\"t0ken\",\"expires_in\":300}");
        } else if (path.endsWith("/rest/openehr/v1/ehr")) {
            if (path.startsWith("/b/") && cdrBDown) {
                respond(exchange, 503, "");
                return;
            }
            exchange.getResponseHeaders().add("Location", base + path + "/ehr-" + ++ehrsCreated);
            respond(exchange, 201, "");
        } else if (pixStatus != null) {
            respond(exchange, pixStatus, pixBody);
        } else {
            Optional.ofNullable(exchange.getRequestHeaders().getFirst("Authorization")).ifPresent(authorizations::add);
            final Map<String, String> query = Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
                    .map(p -> p.split("=", 2))
                    .collect(Collectors.toMap(p -> p[0], p -> URLDecoder.decode(p[1], StandardCharsets.UTF_8)));
            if (exchange.getRequestMethod().equals("PUT") && (feedDown || feedsLeft-- <= 0)) {
                respond(exchange, 503, "");
            } else if (exchange.getRequestMethod().equals("PUT") && path.equals("/pix/fhir/Patient")) {
                final Patient fed = FHIR.newJsonParser().parseResource(Patient.class, body);
                feeds.put(query.get("identifier"), fed);
                pixRecords.put(query.get("identifier"), new ArrayList<>(fed.getIdentifier()));
                respond(exchange, unansweredFeed != null && body.contains(unansweredFeed) ? 503 : 201, "");
            } else if (path.equals("/pix/fhir/Patient/$ihe-pix")) {
                pixQuery(exchange, query.get("sourceIdentifier"), query.get("targetSystem"));
            } else {
                respond(exchange, 404, "");
            }
        }
    }

    private void pixQuery(final HttpExchange exchange, final String source, final String targetSystem) throws IOException {
        final List<Identifier> known = pixRecords.values().stream()
                .filter(ids -> ids.stream().anyMatch(id -> source.equals(id.getSystem() + "|" + id.getValue())))
                .flatMap(List::stream).toList();
        if (known.isEmpty()) {
            final OperationOutcome outcome = new OperationOutcome();
            outcome.addIssue().setSeverity(OperationOutcome.IssueSeverity.ERROR)
                    .setCode(OperationOutcome.IssueType.NOTFOUND);
            respond(exchange, 404, FHIR.newJsonParser().encodeResourceToString(outcome));
            return;
        }
        // two values of a number that a person has only one of: these records can't be one person
        if (known.stream().filter(id -> BSN.equals(id.getSystem())).map(Identifier::getValue).distinct().count() > 1) {
            respond(exchange, 409, "");
            return;
        }
        final Parameters answer = new Parameters();
        answer.addParameter().setName("targetId").setValue(new Reference("Patient/1"));
        known.stream().filter(id -> targetSystem.equals(id.getSystem()))
                .forEach(id -> answer.addParameter().setName("targetIdentifier").setValue(id));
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
