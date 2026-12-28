package com.syntaric.pix;

import ca.uhn.fhir.context.FhirContext;
import com.syntaric.InterceptorProperties;
import com.syntaric.auth.ClientCredentialsTokenProvider;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Patient;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * HTTP client for an IHE PIXm patient identifier cross-reference manager: Mobile Patient Identifier
 * Cross-reference Query (ITI-83) and Patient Identity Feed FHIR (ITI-104).
 */
public class PixmClient {

    private final FhirContext fhirContext;
    private final HttpClient httpClient;
    private final InterceptorProperties.Pix properties;
    private final String baseUrl;
    private final ClientCredentialsTokenProvider tokenProvider;

    public PixmClient(final InterceptorProperties.Pix properties, final FhirContext fhirContext) {
        this.properties = properties;
        this.fhirContext = fhirContext;
        this.baseUrl = properties.getBaseUrl().replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder().connectTimeout(properties.getTimeout()).build();
        this.tokenProvider = properties.getOauth2().isConfigured()
                ? new ClientCredentialsTokenProvider(properties.getOauth2())
                : null;
    }

    /**
     * ITI-83: the identifier that the patient known as {@code sourceSystem|sourceValue} has in
     * {@code targetSystem}.
     *
     * @return empty only when the PIX manager says so: it doesn't know the source identifier, or knows no
     * target identifier for it
     * @throws PixException for every other answer, and for no answer at all
     */
    public Optional<String> findIdentifier(final String sourceSystem, final String sourceValue,
                                           final String targetSystem) {
        final List<String> values = lookup(sourceSystem, sourceValue, targetSystem).orElse(List.of());
        if (values.size() > 1) {
            throw new PixException("PIX manager knows " + values.size() + " identifiers in " + targetSystem
                    + " for one patient");
        }
        return values.stream().findFirst();
    }

    /**
     * ITI-83: whether the PIX manager knows {@code sourceSystem|sourceValue} at all.
     *
     * @throws PixException if it gives no usable answer
     */
    public boolean knows(final String sourceSystem, final String sourceValue, final String targetSystem) {
        return lookup(sourceSystem, sourceValue, targetSystem).isPresent();
    }

    /** The identifiers in the target system, or empty if the source identifier is unknown. */
    private Optional<List<String>> lookup(final String sourceSystem, final String sourceValue,
                                          final String targetSystem) {
        final HttpResponse<String> response = send("lookup", HttpRequest.newBuilder(URI.create(
                baseUrl + "/Patient/$ihe-pix?sourceIdentifier=" + encode(sourceSystem + "|" + sourceValue)
                        + "&targetSystem=" + encode(targetSystem))).GET());

        if (response.statusCode() == 404 && isNotFoundOutcome(response.body())) {
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            throw new PixException("PIX manager lookup failed with status " + response.statusCode());
        }

        final Parameters parameters;
        try {
            parameters = fhirContext.newJsonParser().parseResource(Parameters.class, response.body());
        } catch (final Exception e) {
            // without the cause: a parser message can quote the body
            throw new PixException("PIX manager lookup returned something other than FHIR Parameters");
        }
        return Optional.of(parameters.getParameter().stream()
                .filter(parameter -> "targetIdentifier".equals(parameter.getName()))
                .map(Parameters.ParametersParameterComponent::getValue)
                .filter(Identifier.class::isInstance)
                .map(Identifier.class::cast)
                .filter(identifier -> targetSystem.equals(identifier.getSystem()) && identifier.hasValue())
                .map(Identifier::getValue)
                .distinct()
                .toList());
    }

    /** ITI-104: creates or replaces the patient record that {@code key} identifies. */
    public void feed(final Identifier key, final Patient patient) {
        final HttpResponse<String> response = send("feed", HttpRequest.newBuilder(URI.create(
                        baseUrl + "/Patient?identifier=" + encode(key.getSystem() + "|" + key.getValue())))
                .header("Content-Type", "application/fhir+json")
                .PUT(HttpRequest.BodyPublishers.ofString(
                        fhirContext.newJsonParser().encodeResourceToString(patient))));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new PixException("PIX manager feed failed with status " + response.statusCode());
        }
    }

    /**
     * PIXm answers an unknown identifier with a 404 and an OperationOutcome of code {@code not-found}. A
     * bare 404 comes from a wrong URL or a proxy, and must not pass for "this patient has no EHR".
     */
    private boolean isNotFoundOutcome(final String body) {
        try {
            return fhirContext.newJsonParser().parseResource(OperationOutcome.class, body).getIssue().stream()
                    .anyMatch(issue -> issue.getCode() == OperationOutcome.IssueType.NOTFOUND);
        } catch (final Exception e) {
            return false;
        }
    }

    private HttpResponse<String> send(final String action, final HttpRequest.Builder builder) {
        try {
            builder.header("Accept", "application/fhir+json").timeout(properties.getTimeout());
            if (tokenProvider != null) {
                builder.header("Authorization", "Bearer " + tokenProvider.getToken());
            }
            return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PixException("PIX manager " + action + " interrupted", e);
        } catch (final Exception e) {
            throw new PixException("PIX manager " + action + " failed: no answer", e);
        }
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
