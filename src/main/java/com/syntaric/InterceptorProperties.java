package com.syntaric;

import com.syntaric.auth.ClientCredentialsConfig;
import lombok.Data;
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
        /** Connect timeout, and the time to wait for each answer. */
        private Duration timeout = Duration.ofSeconds(5);
        /** Optional client_credentials token for the PIX manager. */
        private ClientCredentialsConfig oauth2 = new ClientCredentialsConfig();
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
