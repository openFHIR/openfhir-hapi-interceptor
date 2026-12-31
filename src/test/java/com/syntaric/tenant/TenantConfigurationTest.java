package com.syntaric.tenant;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.rest.server.tenant.UrlBaseTenantIdentificationStrategy;
import com.syntaric.InterceptorProperties;
import com.syntaric.InterceptorProperties.Pix;
import com.syntaric.InterceptorProperties.Tenant;
import com.syntaric.auth.ClientCredentialsConfig;
import com.syntaric.openehr.OpenEhrCdrFileLoader;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import com.syntaric.pix.PixConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ByteArrayResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code interceptor.tenants}: what a tenant inherits, and the configurations that the server refuses to start with. */
class TenantConfigurationTest {

    private static final FhirContext FHIR = FhirContext.forR4Cached();
    private static final String TWO_TENANTS = """
            interceptor:
              pix:
                mode: pixm
                base-url: http://pix-1:8080/fhir
                timeout: 7s
                reported-identifier-systems:
                  - http://fhir.nl/fhir/NamingSystem/bsn
                oauth2:
                  token-url: http://auth/token
                  client-id: server
                  client-secret: shared
                  auth-method: basic
              tenants:
                org-a:
                  cdrs: [local]
                  pix:
                    patient-id-system: http://hapi:8080/fhir/org-a/Patient
                    oauth2:
                      client-id: org-a-svc
                org-c:
                  cdrs: [better, second]
                  pix:
                    base-url: http://pix-2:8080/fhir
                    patient-id-system: urn:oid:2.999.2.1
                    reported-identifier-systems: []
                    oauth2:
                      client-id: org-c-svc
                      client-secret: own
                      auth-method: body
            """;

    private final List<CdrEntry> registryFile = new ArrayList<>(List.of(cdr("local"), cdr("better"), cdr("second")));

    // ── inheritance ─────────────────────────────────────────────────────────────────────────────

    @Test
    void aTenantInheritsWhatItLeavesOut() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        assertEquals(List.of("org-a", "org-c"), List.copyOf(properties.getTenants().keySet()));

        final Pix orgA = properties.getPix().with(properties.getTenants().get("org-a").getPix());
        assertEquals(Pix.Mode.PIXM, orgA.getMode());
        assertEquals("http://pix-1:8080/fhir", orgA.getBaseUrl());
        assertEquals("http://hapi:8080/fhir/org-a/Patient", orgA.getPatientIdSystem());
        assertEquals(List.of("http://fhir.nl/fhir/NamingSystem/bsn"), orgA.getReportedIdentifierSystems());
        assertEquals(Duration.ofSeconds(7), orgA.getTimeout());
        assertEquals("http://auth/token", orgA.getOauth2().getTokenUrl());
        assertEquals("org-a-svc", orgA.getOauth2().getClientId());
        assertEquals("shared", orgA.getOauth2().getClientSecret());
        assertEquals(ClientCredentialsConfig.AuthMethod.BASIC, orgA.getOauth2().getAuthMethod());
    }

    @Test
    void whatATenantSetsReplacesTheInheritedValue() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);

        final Pix orgC = properties.getPix().with(properties.getTenants().get("org-c").getPix());
        assertEquals("http://pix-2:8080/fhir", orgC.getBaseUrl());
        assertEquals(List.of(), orgC.getReportedIdentifierSystems());
        assertEquals("own", orgC.getOauth2().getClientSecret());
        assertEquals(ClientCredentialsConfig.AuthMethod.BODY, orgC.getOauth2().getAuthMethod());
    }

    @Test
    void namesAreReportedUnlessTurnedOffForTheServerOrTheTenant() throws IOException {
        assertTrue(new InterceptorProperties().getPix().getReportDemographics());

        final InterceptorProperties properties = bind("""
                interceptor:
                  pix: {report-demographics: false}
                  tenants:
                    org-a: {cdrs: [local]}
                    org-b: {cdrs: [better], pix: {report-demographics: true}}
                """);
        assertFalse(properties.getPix().getReportDemographics());
        assertFalse(properties.getPix().with(properties.getTenants().get("org-a").getPix()).getReportDemographics());
        assertTrue(properties.getPix().with(properties.getTenants().get("org-b").getPix()).getReportDemographics());
    }

    /** All that HAPI allows in a partition name: Spring Boot could have normalised it. */
    @Test
    void tenantNamesAreKeptAsWritten() throws IOException {
        assertEquals(List.of("ORG_a-1", "DEFAULT"), List.copyOf(bind("""
                interceptor:
                  tenants:
                    ORG_a-1: {cdrs: [local]}
                    DEFAULT: {cdrs: [better]}
                """).getTenants().keySet()));
    }

    // ── refused at startup ──────────────────────────────────────────────────────────────────────

    @Test
    void theExampleStarts() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        assertDoesNotThrow(() -> start(properties));
    }

    @ParameterizedTest
    @EnumSource(Pix.Mode.class)
    void aCdrThatIsNotInTheRegistryFileIsRefused(final Pix.Mode mode) throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        properties.getPix().setMode(mode);
        registryFile.remove(2);
        assertRefused(properties, "org-c", "second");
    }

    @ParameterizedTest
    @EnumSource(Pix.Mode.class)
    void aCdrInTwoTenantsIsRefused(final Pix.Mode mode) throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        properties.getPix().setMode(mode);
        properties.getTenants().get("org-c").setCdrs(List.of("better", "local"));
        assertRefused(properties, "org-a", "org-c", "local");
    }

    @Test
    void aTenantWithoutACdrIsRefused() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        properties.getTenants().put("org-d", new Tenant());
        assertRefused(properties, "org-d", "cdrs");
    }

    @Test
    void pixmNeedsAPatientIdSystemForEveryTenant() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        properties.getTenants().get("org-c").getPix().setPatientIdSystem(null);
        assertRefused(properties, "org-c", "patient-id-system");
    }

    @Test
    void pixmNeedsABaseUrlForEveryTenant() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        properties.getPix().setBaseUrl(null);
        assertRefused(properties, "org-a", "base-url");
    }

    @Test
    void twoTenantsWithTheSamePatientIdSystemAreRefused() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        properties.getTenants().get("org-c").getPix().setPatientIdSystem("http://hapi:8080/fhir/org-a/Patient");
        assertRefused(properties, "org-a", "org-c", "patient-id-system");
    }

    @Test
    void twoTenantsThatInheritThePatientIdSystemAreRefused() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        properties.getPix().setPatientIdSystem("http://hapi:8080/fhir/Patient");
        properties.getTenants().values().forEach(tenant -> tenant.getPix().setPatientIdSystem(null));
        assertRefused(properties, "org-a", "org-c", "patient-id-system");
    }

    /** One CDR under two ids: the PIX manager would answer one tenant's lookups with the other's EHRs. */
    @Test
    void twoTenantsWhoseCdrsShareAnEhrIdSystemAreRefusedWithPixm() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        registryFile.get(2).setBaseUrl(registryFile.get(0).getBaseUrl() + "/");
        assertRefused(properties, "local", "second", "ehrIdSystem");

        registryFile.get(2).setEhrIdSystem("urn:test:second");
        assertDoesNotThrow(() -> start(properties));
    }

    @Test
    void localModeNeedsNoPixSettings() throws IOException {
        final InterceptorProperties properties = bind("""
                interceptor:
                  tenants:
                    org-a: {cdrs: [local]}
                    org-b: {cdrs: [better]}
                """);
        assertDoesNotThrow(() -> start(properties));
    }

    @Test
    void theModeIsOneForTheServer() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        properties.getTenants().get("org-a").getPix().setMode(Pix.Mode.LOCAL);
        assertRefused(properties, "org-a", "pix.mode");
    }

    // ── HAPI's own tenant mode ──────────────────────────────────────────────────────────────────

    @Test
    void hapiWithTenantsAndNoTenantConfigurationIsRefused() {
        final IllegalStateException e =
                assertThrows(IllegalStateException.class, () -> checkMode(true, new InterceptorProperties()));
        assertTrue(e.getMessage().contains("interceptor.tenants"), e.getMessage());
    }

    @Test
    void tenantConfigurationOnAHapiWithoutTenantsIsRefused() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        final IllegalStateException e = assertThrows(IllegalStateException.class, () -> checkMode(false, properties));
        assertTrue(e.getMessage().contains("request_tenant_partitioning_mode"), e.getMessage());
    }

    @Test
    void hapiAndTheInterceptorAgree() throws IOException {
        final InterceptorProperties properties = bind(TWO_TENANTS);
        assertDoesNotThrow(() -> checkMode(true, properties));
        assertDoesNotThrow(() -> checkMode(false, new InterceptorProperties()));
    }

    // ── fixture ─────────────────────────────────────────────────────────────────────────────────

    private static InterceptorProperties bind(final String yaml) throws IOException {
        final MutablePropertySources sources = new MutablePropertySources();
        new YamlPropertySourceLoader()
                .load("application.yml", new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)))
                .forEach(sources::addLast);
        return new Binder(ConfigurationPropertySources.from(sources))
                .bind("interceptor", InterceptorProperties.class).get();
    }

    private void start(final InterceptorProperties properties) {
        new PixConfiguration().pixManager(properties, null, new OpenEhrCdrRegistry(new OpenEhrCdrFileLoader(properties) {
            @Override
            public List<CdrEntry> load() {
                return registryFile;
            }
        }), FHIR);
    }

    private void assertRefused(final InterceptorProperties properties, final String... named) {
        final IllegalStateException e = assertThrows(IllegalStateException.class, () -> start(properties));
        for (final String name : named) {
            assertTrue(e.getMessage().contains(name), e.getMessage());
        }
    }

    private static void checkMode(final boolean tenants, final InterceptorProperties properties) {
        final RestfulServer server = new RestfulServer(FHIR);
        if (tenants) {
            server.setTenantIdentificationStrategy(new UrlBaseTenantIdentificationStrategy());
        }
        final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerBeanDefinition("restfulServer", new RootBeanDefinition(RestfulServer.class, () -> server));
        new TenantModeCheck(beans.getBeanProvider(RestfulServer.class), properties).afterSingletonsInstantiated();
    }

    private static CdrEntry cdr(final String id) {
        final CdrEntry entry = new CdrEntry();
        entry.setId(id);
        entry.setBaseUrl("http://" + id + ":8080/rest");
        return entry;
    }
}
