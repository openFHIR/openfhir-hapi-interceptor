package com.syntaric.pix;

import com.syntaric.InterceptorProperties;
import com.syntaric.PixManager;
import com.syntaric.openehr.Constants;
import com.syntaric.openehr.OpenEhrCdrFileLoader.CdrEntry;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.r4.model.CodeType;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    private static final String DATA_ABSENT_REASON = "http://hl7.org/fhir/StructureDefinition/data-absent-reason";

    private final PixmClient client;
    private final LocalPixManager local;
    private final OpenEhrCdrRegistry cdrRegistry;
    private final InterceptorProperties.Pix properties;
    private final String tenant;

    /** @param tenant the HAPI tenant that the patients are in, or {@code null} on a server without tenants */
    public PixmPixManager(final PixmClient client, final LocalPixManager local, final OpenEhrCdrRegistry cdrRegistry,
                          final InterceptorProperties.Pix properties, final String tenant) {
        this.client = client;
        this.local = local;
        this.cdrRegistry = cdrRegistry;
        this.properties = properties;
        this.tenant = tenant;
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
     * Removes the EHR IDs that a new patient is sent with, for every CDR: they can belong to the patient that this
     * one was copied from, and later nobody could tell.
     */
    @Override
    public void beforePatientCreated(final Patient patient) {
        patient.getIdentifier().removeIf(id -> Constants.EHRID_SYSTEM.equals(id.getSystem()));
    }

    @Override
    public String ensureEhr(final String patientId, final CdrEntry cdr) {
        return resolveEhrId(patientId, cdr)
                .orElseGet(() -> provision(patientId, List.of(cdr), false).get(0).getValue());
    }

    /**
     * Creates an EHR only when the PIX manager knows none. An EHR ID that a new patient was sent with is ignored:
     * it can belong to the patient that this one was copied from.
     */
    @Override
    public List<Identifier> provisionEhrs(final String patientId, final List<CdrEntry> cdrs) {
        return provision(patientId, cdrs, true);
    }

    /**
     * Links the EHR that the PIX manager knows. If there is none, an existing patient's own copy comes next: it
     * was never reported, because the patient predates the PIX manager or a report failed. Else creates an EHR.
     *
     * <p>Asking first also means that nothing is created while the PIX manager is down. And nothing is reported
     * until every EHR exists: if one CDR fails while a patient is being created, HAPI rolls the patient back,
     * and the PIX manager must not be left with links to it.
     */
    private List<Identifier> provision(final String patientId, final List<CdrEntry> cdrs, final boolean isNew) {
        final List<Optional<String>> known = cdrs.stream().map(cdr -> resolveEhrId(patientId, cdr)
                .or(() -> isNew ? Optional.empty() : findUnreported(patientId, cdr))).toList();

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

    /**
     * Reports the patient again when something that the PIX manager gets was added, corrected or removed.
     *
     * <p>All EHRs are looked up before the first one is reported. Between two reports, the PIX manager has the old
     * identifiers in one record and the new ones in another, and may refuse to say whose they are.
     *
     * <p>If a report fails, HAPI rolls the update back, so the patient is reported again as before the update.
     */
    @Override
    public void onPatientUpdated(final Patient before, final Patient after) {
        if (before != null && reportedIdentifiers(before).equals(reportedIdentifiers(after))
                && sameDemographics(demographics(before), demographics(after))) {
            return;
        }
        final String patientId = after.getIdElement().getIdPart();
        final Map<CdrEntry, String> ehrIds = new LinkedHashMap<>();
        for (final CdrEntry cdr : cdrRegistry.entries(tenant)) {
            resolveEhrId(patientId, cdr).ifPresent(ehrId -> ehrIds.put(cdr, ehrId));
        }

        final List<CdrEntry> attempted = new ArrayList<>();
        try {
            ehrIds.forEach((cdr, ehrId) -> {
                attempted.add(cdr);
                report(patientId, after, cdr, ehrId);
            });
        } catch (final RuntimeException e) {
            if (before != null) {
                attempted.forEach(cdr -> restore(patientId, before, cdr, ehrIds.get(cdr), e));
            }
            throw e;
        }
    }

    /** Also for the EHR whose report failed: the PIX manager may have stored it and only its answer got lost. */
    private void restore(final String patientId, final Patient before, final CdrEntry cdr, final String ehrId,
                         final RuntimeException cause) {
        try {
            report(patientId, before, cdr, ehrId);
        } catch (final RuntimeException e) {
            cause.addSuppressed(e);
            log.error("The PIX manager may be left with the rejected details of patient {} for its EHR in CDR '{}'. "
                    + "Lookups for this patient can fail until that record is corrected there", patientId, cdr.getId());
        }
    }

    /**
     * The copy on the patient, for an EHR that the PIX manager doesn't know. If it does know the EHR, but not for
     * this patient, then this one was probably copied from the patient that the EHR belongs to.
     */
    private Optional<String> findUnreported(final String patientId, final CdrEntry cdr) {
        final Optional<String> ehrId = LocalPixManager.ehrIdOf(local.readPatient(patientId), cdr);
        if (ehrId.isPresent()
                && client.knows(cdr.getEhrIdSystem(), ehrId.get(), properties.getPatientIdSystem())) {
            throw new PixException("The EHR ID on patient " + patientId + " for CDR '" + cdr.getId() + "' is not "
                    + "linked to this patient in the PIX manager. Remove it from the patient if it was copied from "
                    + "another one");
        }
        return ehrId;
    }

    private void report(final String patientId, final Patient patient, final CdrEntry cdr, final String ehrId) {
        final Identifier key = new Identifier().setSystem(cdr.getEhrIdSystem()).setValue(ehrId);
        final Patient feed = demographics(patient);
        feed.addIdentifier(key);
        feed.addIdentifier().setSystem(properties.getPatientIdSystem()).setValue(patientId);
        reportedIdentifiers(patient).forEach(token ->
                feed.addIdentifier().setSystem(token.system()).setValue(token.value()));
        client.feed(key, feed);
        log.info("Reported the EHR of patient {} in CDR '{}' to the PIX manager", patientId, cdr.getId());
    }

    /**
     * What is reported besides identifiers. PIXm requires a name, or the reason why there is none.
     */
    private Patient demographics(final Patient patient) {
        final Patient demographics = new Patient();
        if (!patient.hasName()) {
            demographics.addName().addExtension(DATA_ABSENT_REASON, new CodeType("unknown"));
        }
        if (Boolean.TRUE.equals(properties.getReportDemographics())) {
            patient.getName().forEach(name -> demographics.addName(name.copy()));
            demographics.setBirthDateElement(patient.getBirthDateElement().copy());
            demographics.setGenderElement(patient.getGenderElement().copy());
        } else if (patient.hasName()) {
            demographics.addName().addExtension(DATA_ABSENT_REASON, new CodeType("masked"));
        }
        return demographics;
    }

    /** {@code equalsDeep} takes the birth dates 1970 and 1970-01-01 for the same. */
    private static boolean sameDemographics(final Patient one, final Patient other) {
        return one.equalsDeep(other) && Objects.equals(one.getBirthDateElement().asStringValue(),
                other.getBirthDateElement().asStringValue());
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
