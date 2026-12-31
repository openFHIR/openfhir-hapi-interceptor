package com.syntaric;

import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import com.syntaric.auth.ClientCredentialsConfig;
import lombok.Data;
import org.apache.commons.lang3.ObjectUtils;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Single authoritative {@code @ConfigurationProperties} bean for the {@code interceptor} prefix.
 * Consolidates CDR config, FHIR create filter, and FHIR query filter settings to avoid
 * Spring Boot's silent empty-binding issue with multiple beans sharing the same prefix root.
 *
 * <pre>
 * interceptor:
 *   cdrs-config-file: /etc/cdrs.yml
 *   fhir-create-filter:
 *     intercepted-profiles:
 *       - http://hl7.org/fhir/uv/ips/StructureDefinition/Composition-uv-ips
 *   fhir-query-filter:
 *     rules:
 *       - template-id: International Patient Summary
 *         fhir-query:
 *           _resourceType: AllergyIntolerance
 * </pre>
 */
@Component
@ConfigurationProperties(prefix = "interceptor")
@Data
public class InterceptorProperties {

    /**
     * Path on disk to the YAML file containing the CDR registry.
     * Re-read on every request; no restart required when the file changes.
     */
    private String cdrsConfigFile;

    private FhirCreateFilter fhirCreateFilter = new FhirCreateFilter();
    private FhirQueryFilter fhirQueryFilter = new FhirQueryFilter();
    private Ips ips = new Ips();
    private Pix pix = new Pix();
    /** What each tenant of this HAPI server has of its own, by tenant name. Empty on a server without tenants. */
    private Map<String, Tenant> tenants = new LinkedHashMap<>();

    /**
     * The settings of the tenant that a request is for, on a server with tenants.
     *
     * @throws InvalidRequestException if the request names no tenant, or one that isn't configured: falling back to
     *                                 anything would reach the patients or the CDR of another tenant
     */
    public Tenant requireTenant(final String name) {
        final Tenant tenant = name == null ? null : tenants.get(name);
        if (tenant == null) {
            throw new InvalidRequestException(name == null
                    ? "This server has tenants, and the request names none"
                    : "Tenant '" + name + "' is not configured in interceptor.tenants");
        }
        return tenant;
    }

    /** One HAPI tenant: a patient registry of its own, with its own CDRs. */
    @Data
    public static class Tenant {
        /** Ids from the CDR registry file. The first one is used for a request that names no CDR. */
        private List<String> cdrs = new ArrayList<>();
        /** Replaces the values in {@code interceptor.pix}. What is {@code null} here is inherited from there. */
        private Pix pix = Pix.unset();
    }

    /** Where the EHR ID that a patient has in each CDR is kept. */
    @Data
    public static class Pix {

        public enum Mode {
            /** On the Patient in this HAPI server only. */
            LOCAL,
            /** In a central IHE PIXm manager, with a copy on the Patient. */
            PIXM
        }

        private Mode mode = Mode.LOCAL;
        /** FHIR base URL of the PIX manager, e.g. {@code http://pix:8080/fhir}. Required for {@code pixm}. */
        private String baseUrl;
        /** Identifier system under which the PIX manager knows this server's Patient ids. Required for {@code pixm}. */
        private String patientIdSystem;
        /** Systems of the Patient identifiers to report along with an EHR ID, such as a national patient number. */
        private List<String> reportedIdentifierSystems = new ArrayList<>();
        /**
         * Whether to report the names, birth date and gender of the Patient too. If not, a name is reported as masked.
         */
        private Boolean reportDemographics = true;
        /** Connect timeout, and the time to wait for each answer. */
        private Duration timeout = Duration.ofSeconds(5);
        /** Optional client_credentials token for the PIX manager. */
        private ClientCredentialsConfig oauth2 = new ClientCredentialsConfig();

        static Pix unset() {
            final Pix unset = new Pix();
            unset.mode = null;
            unset.reportedIdentifierSystems = null;
            unset.reportDemographics = null;
            unset.timeout = null;
            unset.oauth2 = ClientCredentialsConfig.unset();
            return unset;
        }

        /** These settings, with the ones that a tenant sets itself in their place. */
        public Pix with(final Pix own) {
            final Pix merged = new Pix();
            merged.mode = mode;
            merged.baseUrl = ObjectUtils.defaultIfNull(own.baseUrl, baseUrl);
            merged.patientIdSystem = ObjectUtils.defaultIfNull(own.patientIdSystem, patientIdSystem);
            merged.reportedIdentifierSystems =
                    ObjectUtils.defaultIfNull(own.reportedIdentifierSystems, reportedIdentifierSystems);
            merged.reportDemographics = ObjectUtils.defaultIfNull(own.reportDemographics, reportDemographics);
            merged.timeout = ObjectUtils.defaultIfNull(own.timeout, timeout);
            merged.oauth2 = oauth2.with(own.oauth2);
            return merged;
        }
    }

    @Data
    public static class Ips {
        /** openEHR template ID used by the IPS $summary operation. */
        private String templateId = "International Patient Summary";
    }

    @Data
    public static class FhirCreateFilter {
        /**
         * Composition profile URLs that should be intercepted and forwarded to OpenEHR.
         * Defaults to the IPS Composition profile.
         */
        private List<String> interceptedProfiles = new ArrayList<>(List.of(
                "http://hl7.org/fhir/uv/ips/StructureDefinition/Composition-uv-ips"
        ));
    }

    @Data
    public static class FhirQueryFilter {
        private List<Rule> rules = new ArrayList<>();
    }

    @Data
    public static class Rule {

        /**
         * FHIR query parameters that must all be present on the request for this rule to match.
         * Use the special key {@code _resourceType} to match the resource type in the URI path.
         */
        private Map<String, String> fhirQuery = new LinkedHashMap<>();
    }
}
