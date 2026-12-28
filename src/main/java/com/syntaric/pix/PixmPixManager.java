package com.syntaric.pix;

import com.syntaric.InterceptorProperties;
import com.syntaric.PixManager;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Looks EHR IDs up in a central PIX manager and reports every EHR it creates there, so that others (such as
 * an openEHR federation gateway) can find them too.
 *
 * <p>The patient in the HAPI store still gets a copy of each EHR ID, as in {@link LocalPixManager}, for
 * clients that read it there. The PIX manager's answer always wins over the copy.
 */
@Slf4j
public class PixmPixManager implements PixManager {

    private final PixmClient client;
    private final LocalPixManager local;
    private final OpenEhrCdrRegistry cdrRegistry;
    private final InterceptorProperties.Pix properties;

    public PixmPixManager(final PixmClient client, final LocalPixManager local,
                          final OpenEhrCdrRegistry cdrRegistry, final InterceptorProperties.Pix properties) {
        this.client = client;
        this.local = local;
        this.cdrRegistry = cdrRegistry;
        this.properties = properties;
    }

    /**
     * Asks by this server's patient id first, then by the identifiers that are reported. The second step finds
     * the EHR of a person who is registered here more than once, or was deleted and registered again.
     */
    @Override
    public Optional<String> resolveEhrId(final String patientId, final CdrEntry cdr) {
        final Optional<String> byPatientId =
                client.findIdentifier(properties.getPatientIdSystem(), patientId, cdr.getEhrIdSystem());
        if (byPatientId.isPresent()) {
            return byPatientId;
        }
        final Set<String> ehrIds = reportedIdentifiers(local.readPatient(patientId)).stream()
                .flatMap(id -> client.findIdentifier(id.system(), id.value(), cdr.getEhrIdSystem()).stream())
                .collect(Collectors.toSet());
        if (ehrIds.size() > 1) {
            throw new PixException("The identifiers of patient " + patientId + " belong to different EHRs in CDR '"
                    + cdr.getId() + "'");
        }
        return ehrIds.stream().findFirst();
    }

    /**
     * Creates an EHR only when neither the PIX manager nor the patient has one. A copy on the patient that the
     * PIX manager doesn't know was never reported: the patient predates the PIX manager, or a report failed.
     *
     * <p>Asking first also means that nothing is created while the PIX manager is down. And nothing is reported
     * until every EHR exists: if one CDR fails while a patient is being created, HAPI rolls the patient back,
     * and the PIX manager must not be left with links to it.
     */
    @Override
    public List<Identifier> provisionEhrs(final String patientId, final List<CdrEntry> cdrs) {
        final List<Optional<String>> known = cdrs.stream().map(cdr -> resolveEhrId(patientId, cdr)
                .or(() -> LocalPixManager.ehrIdOf(local.readPatient(patientId), cdr))).toList();

        final List<Identifier> ehrIds = new ArrayList<>();
        for (int i = 0; i < cdrs.size(); i++) {
            final CdrEntry cdr = cdrs.get(i);
            ehrIds.add(local.link(patientId, cdr, known.get(i).orElseGet(() -> local.createEhr(cdr))));
        }

        final Patient patient = local.readPatient(patientId);
        for (int i = 0; i < cdrs.size(); i++) {
            report(patientId, patient, cdrs.get(i), ehrIds.get(i).getValue());
        }
        return ehrIds;
    }

    /** Reports the patient again when an identifier the PIX manager matches on was added, corrected or removed. */
    @Override
    public void onPatientUpdated(final Patient before, final Patient after) {
        if (before != null && reportedIdentifiers(before).equals(reportedIdentifiers(after))) {
            return;
        }
        final String patientId = after.getIdElement().getIdPart();
        for (final CdrEntry cdr : cdrRegistry.entries()) {
            resolveEhrId(patientId, cdr).ifPresent(ehrId -> report(patientId, after, cdr, ehrId));
        }
    }

    private void report(final String patientId, final Patient patient, final CdrEntry cdr, final String ehrId) {
        final Identifier key = new Identifier().setSystem(cdr.getEhrIdSystem()).setValue(ehrId);
        final Patient feed = new Patient();
        feed.addIdentifier(key);
        feed.addIdentifier().setSystem(properties.getPatientIdSystem()).setValue(patientId);
        reportedIdentifiers(patient).forEach(token ->
                feed.addIdentifier().setSystem(token.system()).setValue(token.value()));
        client.feed(key, feed);
        log.info("Reported the EHR of patient {} in CDR '{}' to the PIX manager", patientId, cdr.getId());
    }

    private record Token(String system, String value) {
    }

    private Set<Token> reportedIdentifiers(final Patient patient) {
        return patient.getIdentifier().stream()
                .filter(id -> id.hasValue() && properties.getReportedIdentifierSystems().contains(id.getSystem()))
                .map(id -> new Token(id.getSystem(), id.getValue()))
                .collect(Collectors.toSet());
    }
}
