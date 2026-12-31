#!/bin/bash
set -e

# ── Colours (only when writing to a terminal — keeps CI logs clean) ──────────
if [ -t 1 ] && [ "${TERM:-dumb}" != "dumb" ] && command -v tput > /dev/null 2>&1; then
    RESET=$(tput sgr0)
    BOLD=$(tput bold)
    GREEN=$(tput setaf 2)
    CYAN=$(tput setaf 6)
    YELLOW=$(tput setaf 3)
    RED=$(tput setaf 1)
else
    RESET='' BOLD='' GREEN='' CYAN='' YELLOW='' RED=''
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COLLECTION="$SCRIPT_DIR/openFHIR HAPI Interceptor Tests.postman_collection.json"

# ── Helpers ───────────────────────────────────────────────────────────────────
log()  { echo -e "${CYAN}${BOLD}[test.sh]${RESET} $*"; }
ok()   { echo -e "${GREEN}${BOLD}[test.sh] ✓ $*${RESET}"; }
warn() { echo -e "${YELLOW}${BOLD}[test.sh] ⚠ $*${RESET}"; }
fail() { echo -e "${RED}${BOLD}[test.sh] ✗ $*${RESET}"; exit 1; }

wait_for_http() {
    local url=$1
    local label=${2:-"$url"}
    local timeout=${3:-120}
    log "Waiting for $label to be ready..."
    local elapsed=0
    until curl -sf "$url" > /dev/null 2>&1; do
        sleep 2
        elapsed=$((elapsed + 2))
        if [ $elapsed -ge $timeout ]; then
            fail "Timed out waiting for $label after ${timeout}s"
        fi
    done
    ok "$label is ready"
}

wait_for_http_status() {
    local url=$1
    local expected_status=$2
    local label=${3:-"$url"}
    local timeout=${4:-180}
    log "Waiting for $label to return HTTP $expected_status..."
    local elapsed=0
    until [ "$(curl -s -o /dev/null -w '%{http_code}' "$url")" = "$expected_status" ]; do
        sleep 2
        elapsed=$((elapsed + 2))
        if [ $elapsed -ge $timeout ]; then
            fail "Timed out waiting for $label to return HTTP $expected_status after ${timeout}s"
        fi
    done
    ok "$label is ready"
}

wait_for_log() {
    local container=$1
    local pattern=$2
    local timeout=${3:-120}
    log "Waiting for container '$container' to log: $pattern"
    local elapsed=0
    until docker logs "$container" 2>&1 | grep -q "$pattern"; do
        sleep 2
        elapsed=$((elapsed + 2))
        if [ $elapsed -ge $timeout ]; then
            fail "Timed out waiting for '$container' log pattern after ${timeout}s"
        fi
    done
    ok "Container '$container' is ready"
}

cleanup() {
    local status=${1:-0}
    cd "$SCRIPT_DIR"

    # On failure, capture the container logs before the stack is destroyed —
    # otherwise a CI failure is undiagnosable.
    if [ "$status" -ne 0 ]; then
        warn "Run failed (exit $status) — dumping container logs to $SCRIPT_DIR/docker-logs.txt"
        docker compose logs --no-color --tail=400 > "$SCRIPT_DIR/docker-logs.txt" 2>&1 || true
        cat "$SCRIPT_DIR/docker-logs.txt" || true
    fi

    log "Tearing down containers..."
    docker compose down -v --remove-orphans 2>/dev/null || true
}

# ── Preflight checks ──────────────────────────────────────────────────────────
command -v docker  > /dev/null || fail "'docker' not found in PATH"
command -v newman  > /dev/null || fail "'newman' not found — install with: npm install -g newman"

if [ ! -f "$SCRIPT_DIR/licenses/openfhir-license.json" ]; then
    fail "Missing $SCRIPT_DIR/licenses/openfhir-license.json — copy your openFHIR license here before running tests"
fi

# ── Step 1: Bring up docker-compose (always rebuilds hapi from source) ───────
cd "$SCRIPT_DIR"

# Ensure any previous run is cleaned up
docker compose down -v --remove-orphans 2>/dev/null || true

log "Starting containers (rebuilding hapi from source)..."
docker compose up -d --build

# Register cleanup on exit (success or failure), passing the exit status through
trap 'cleanup $?' EXIT

# ── Step 3: Wait for all services ────────────────────────────────────────────
wait_for_log  "mongodb-test"          "Waiting for connections"         60
wait_for_log  "hapi-postgres-test"    "database system is ready"        60
wait_for_log  "ehrbase-postgres-test" "database system is ready"        60
wait_for_http "http://localhost:8081/ehrbase/rest/openehr/v1/definition/template/adl1.4" \
              "EHRbase"               180
wait_for_http "http://localhost:8080/health" \
              "openFHIR"             180
wait_for_http_status "http://localhost:4080/fhir/metadata" \
                     "200" "HAPI FHIR" 240

# ── Step 4: Run Newman ────────────────────────────────────────────────────────
log "Running Postman collection with Newman..."
newman run "$COLLECTION" \
    --reporters cli,junit \
    --reporter-junit-export "$SCRIPT_DIR/newman-report.xml" \
    --bail

ok "All Newman tests passed!"

# ── Step 5: Central PIX manager (interceptor.pix.mode=pixm) ──────────────────
log "Restarting HAPI with a central PIX manager..."
PIX_MODE=pixm docker compose up -d hapi
wait_for_http_status "http://localhost:4080/fhir/metadata" "200" "HAPI FHIR (pixm)" 240

PERSON_SYSTEM="http://example.org/person-number"
EHR_SYSTEM="http://ehrbase-test:8080/ehrbase/rest/openehr/ehr-id"
SECOND_EHR_SYSTEM="http://example.org/second/ehr-id"    # tests/config/cdrs.yml

# lookup <person number> <ehr-id system> → the PIX manager's answer, HTTP status on the last line
lookup() {
    curl -s -w '\n%{http_code}' -G http://localhost:4081/fhir/Patient/\$ihe-pix \
        --data-urlencode "sourceIdentifier=$PERSON_SYSTEM|$1" --data-urlencode "targetSystem=$2"
}
# create_patient <person number> → the response body, HTTP status on the last line
create_patient() {
    curl -s -w '\n%{http_code}' -X POST -H 'Content-Type: application/fhir+json' \
        -d "{\"resourceType\":\"Patient\",\"identifier\":[{\"system\":\"$PERSON_SYSTEM\",\"value\":\"$1\"}]}" \
        http://localhost:4080/fhir/Patient
}
# ehr_id <response> → the EHR ID on the patient
ehr_id() { tr -d ' \n' <<< "$1" | sed -n 's/.*ehr-id","value":"\([^"]*\)".*/\1/p'; }
ehr_count() {
    docker exec ehrbase-postgres-test psql -U postgres -d ehrbase -Atc 'select count(*) from ehr.ehr'
}

FIRST=$(create_patient 1001)
EHR_ID=$(ehr_id "$FIRST")
[ -n "$EHR_ID" ] || fail "pixm: patient has no EHR identifier: $FIRST"
grep -q "\"$EHR_ID\"" <<< "$(lookup 1001 "$EHR_SYSTEM")" || fail "pixm: the PIX manager does not know the new EHR"
ok "pixm: new EHR reported to the PIX manager"

[ "$(ehr_id "$(create_patient 1001)")" = "$EHR_ID" ] || fail "pixm: a person registered twice got a second EHR"
ok "pixm: a person registered twice keeps one EHR"

COPY=$(curl -s -X POST -H 'Content-Type: application/fhir+json' http://localhost:4080/fhir/Patient \
    -d "{\"resourceType\":\"Patient\",\"identifier\":[{\"system\":\"$PERSON_SYSTEM\",\"value\":\"1003\"},{\"system\":\"http://openehr.org/NamingSystem/ehr-id\",\"value\":\"$EHR_ID\",\"assigner\":{\"display\":\"local\"}},{\"system\":\"http://openehr.org/NamingSystem/ehr-id\",\"value\":\"$EHR_ID\",\"assigner\":{\"display\":\"other\"}}]}")
COPY_ID=$(tr -d ' \n' <<< "$COPY" | sed -n 's/.*"resourceType":"Patient","id":"\([^"]*\)".*/\1/p')
[ -n "$COPY_ID" ] || fail "pixm: patient create failed: $COPY"
COPY="$COPY $(curl -s "http://localhost:4080/fhir/Patient/$COPY_ID")"
[ -n "$(ehr_id "$COPY")" ] || fail "pixm: a copied patient got no EHR: $COPY"
! grep -q "$EHR_ID" <<< "$COPY" || fail "pixm: a copied patient got the EHR of the original: $COPY"
ok "pixm: a patient copied from another one gets its own EHR"

TWO=$(curl -s -X POST -H 'Content-Type: application/fhir+json' -H 'X-OpenEhrCdr: local,second' \
    -d "{\"resourceType\":\"Patient\",\"identifier\":[{\"system\":\"$PERSON_SYSTEM\",\"value\":\"1004\"}]}" \
    http://localhost:4080/fhir/Patient | tr -d ' \n')
TWO_ID=$(sed -n 's/.*"resourceType":"Patient","id":"\([^"]*\)".*/\1/p' <<< "$TWO")
STATUS=$(curl -s -o /dev/null -w '%{http_code}' -X PUT -H 'Content-Type: application/fhir+json' \
    -d "${TWO/\"1004\"/\"1005\"}" "http://localhost:4080/fhir/Patient/$TWO_ID")
[ "$STATUS" = 200 ] || fail "pixm: correcting the person number of a patient with two EHRs answered $STATUS, expected 200"
for SYSTEM in "$EHR_SYSTEM" "$SECOND_EHR_SYSTEM"; do
    grep -q targetIdentifier <<< "$(lookup 1005 "$SYSTEM")" || fail "pixm: no EHR in $SYSTEM for the corrected number"
done
[ "$(lookup 1004 "$EHR_SYSTEM" | tail -n1)" = 404 ] || fail "pixm: the old person number still finds the patient"
ok "pixm: a corrected person number replaces the old one for the EHRs in both CDRs"

# named <person number> <family name> → a Patient with more than the PIX manager should get
named() {
    echo "{\"resourceType\":\"Patient\",\"identifier\":[{\"system\":\"$PERSON_SYSTEM\",\"value\":\"$1\"}],
        \"name\":[{\"family\":\"$2\",\"given\":[\"Anna\"]}],\"gender\":\"female\",\"birthDate\":\"1970-05-01\",
        \"address\":[{\"city\":\"Testdam\"}]}"
}
# demographics <ehr-id system> <EHR ID> → what the PIX manager got with that EHR, besides identifiers
demographics() {
    curl -s -G http://localhost:4081/demographics --data-urlencode "identifier=$1|$2"
}
NAMED=$(curl -s -X POST -H 'Content-Type: application/fhir+json' -d "$(named 1006 Testpatient)" http://localhost:4080/fhir/Patient | tr -d ' \n')
NAMED_ID=$(sed -n 's/.*"resourceType":"Patient","id":"\([^"]*\)".*/\1/p' <<< "$NAMED")
NAMED_EHR=$(ehr_id "$NAMED")
EXPECTED='{"birthDate": "1970-05-01", "gender": "female", "name": [{"family": "Testpatient", "given": ["Anna"]}]}'
GOT=$(demographics "$EHR_SYSTEM" "$NAMED_EHR")
[ "$GOT" = "$EXPECTED" ] || fail "pixm: the PIX manager got $GOT, expected $EXPECTED"
STATUS=$(curl -s -o /dev/null -w '%{http_code}' -X PUT -H 'Content-Type: application/fhir+json' \
    -d "${NAMED/Testpatient/Changed}" "http://localhost:4080/fhir/Patient/$NAMED_ID")
[ "$STATUS" = 200 ] || fail "pixm: changing a name answered $STATUS, expected 200"
GOT=$(demographics "$EHR_SYSTEM" "$NAMED_EHR")
[ "$GOT" = "${EXPECTED/Testpatient/Changed}" ] || fail "pixm: after a changed name the PIX manager has $GOT"
ok "pixm: names, birth date and gender are reported, also when they change"

# register <family name> <CDR> → the same person as the last one with that name, but no identifier in common
register() {
    curl -s -X POST -H 'Content-Type: application/fhir+json' -H "X-OpenEhrCdr: $2" http://localhost:4080/fhir/Patient \
        -d "{\"resourceType\":\"Patient\",\"name\":[{\"family\":\"$1\"}],\"gender\":\"female\",\"birthDate\":\"1970-05-01\"}" | tr -d ' \n'
}
for CDRS in "local $EHR_SYSTEM" "second $SECOND_EHR_SYSTEM"; do
    ONE=$(register "Twice-${CDRS% *}" local); ONE_ID=$(sed -n 's/.*"resourceType":"Patient","id":"\([^"]*\)".*/\1/p' <<< "$ONE")
    TWO=$(register "Twice-${CDRS% *}" "${CDRS% *}"); TWO_EHR=$(ehr_id "$TWO")
    [ -n "$TWO_EHR" ] && [ "$TWO_EHR" != "$(ehr_id "$ONE")" ] || fail "pixm: two registrations should have an EHR each: $TWO"
    TWO_RECORD=$(curl -s http://localhost:4081/records | grep -o "\"${CDRS#* }|$TWO_EHR\": \[[^]]*\]")
    STATUS=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:4080/fhir/AllergyIntolerance?patient=$ONE_ID")
    [ "$STATUS" = 200 ] || fail "pixm: a query for a person registered twice answered $STATUS, expected 200"
    STATUS=$(curl -s -o /dev/null -w '%{http_code}' -X PUT -H 'Content-Type: application/fhir+json' \
        -d "${ONE/1970-05-01/1970-05-02}" "http://localhost:4080/fhir/Patient/$ONE_ID")
    [ "$STATUS" = 200 ] || fail "pixm: changing one of two registrations answered $STATUS, expected 200"
    grep -q 1970-05-02 <<< "$(demographics "$EHR_SYSTEM" "$(ehr_id "$ONE")")" || fail "pixm: the changed registration is not reported"
    grep -q 1970-05-01 <<< "$(demographics "${CDRS#* }" "$TWO_EHR")" || fail "pixm: the other registration was reported as well"
    grep -qF "$TWO_RECORD" <<< "$(curl -s http://localhost:4081/records)" || fail "pixm: the other registration lost its record"
done
ok "pixm: two registrations that the PIX manager links by name keep their own EHR and record"

BEFORE=$(ehr_count)
docker compose stop -t 1 pix-manager
STATUS=$(create_patient 1002 | tail -n1)
[ "$STATUS" = 500 ] || fail "pixm: patient create with the PIX manager down answered $STATUS, expected 500"
[ "$(ehr_count)" = "$BEFORE" ] || fail "pixm: an EHR was created with the PIX manager down"
ok "pixm: no EHR is created while the PIX manager is down"

# ── Step 6: HAPI tenants (tests/config/application-tenants.yml) ──────────────
# org-a has CDR 'local', org-b has CDR 'second'. The PIX manager starts again without any records.
log "Restarting HAPI with two tenants..."
PIX_MODE=pixm HAPI_PROFILE=tenants docker compose up -d hapi pix-manager
wait_for_http "http://localhost:4081/records" "PIX manager" 60
wait_for_http_status "http://localhost:4080/fhir/metadata" "200" "HAPI FHIR (tenants)" 240

# in_tenant <method> <tenant>[/path] <body, or ''> [curl option...] → the response in one line, HTTP status on the last
in_tenant() {
    local method=$1 path=$2 body=$3
    shift 3
    curl -s -w '\n%{http_code}' -X "$method" -H 'Content-Type: application/fhir+json' ${body:+-d "$body"} "$@" \
        "http://localhost:4080/fhir/$path" | tr -d '\r' | sed 's/^ *//; s/": /":/g' | awk 'NR > 1 { printf "%s", last } { last = $0 } END { print ""; print last }'
}
status_of()  { tail -n1 <<< "$1"; }
body_of()    { head -n1 <<< "$1"; }
patient_id() { sed -n '1s/.*"resourceType":"Patient","id":"\([^"]*\)".*/\1/p' <<< "$1"; }
person()     { echo "{\"resourceType\":\"Patient\",\"identifier\":[{\"system\":\"$PERSON_SYSTEM\",\"value\":\"$1\"}]}"; }
# record <ehr-id system> <EHR ID> → the identifiers that the PIX manager has with that EHR
record() { curl -s http://localhost:4081/records | tr -d ' \n' | grep -o "\"$1|$2\":\[[^]]*\]" || true; }
# compositions <EHR ID> → how many compositions the EHR has
compositions() {
    docker exec ehrbase-postgres-test psql -U postgres -d ehrbase -Atc \
        "select count(distinct vo_id) from ehr.comp_version where ehr_id = '$1'"
}
# allergy <patient id> → a Bundle that goes to openEHR
allergy() {
    echo '{"resourceType":"Bundle","type":"transaction","entry":[{"request":{"method":"POST","url":"AllergyIntolerance"},
        "resource":{"resourceType":"AllergyIntolerance",
            "meta":{"profile":["http://nictiz.nl/fhir/StructureDefinition/zib-AllergyIntolerance"]},
            "clinicalStatus":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/allergyintolerance-clinical","code":"active"}]},
            "verificationStatus":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/allergyintolerance-verification","code":"confirmed"}]},
            "category":["biologic"],"criticality":"high",
            "code":{"coding":[{"system":"http://snomed.info/sct","code":"288328004","display":"Bee venom"}]},
            "patient":{"reference":"Patient/'"$1"'"},"onsetDateTime":"2008-11-08"}}]}'
}

for PARTITION in "1 org-a" "2 org-b"; do
    CREATED=$(in_tenant POST 'DEFAULT/$partition-management-create-partition' "{\"resourceType\":\"Parameters\",\"parameter\":[
        {\"name\":\"id\",\"valueInteger\":${PARTITION% *}},{\"name\":\"name\",\"valueCode\":\"${PARTITION#* }\"}]}")
    [ "$(status_of "$CREATED")" = 200 ] || fail "tenants: creating partition ${PARTITION#* } failed: $CREATED"
done

IN_A=$(in_tenant POST org-a/Patient "$(person 2001)")
IN_B=$(in_tenant POST org-b/Patient "$(person 2001)")
EHR_A=$(ehr_id "$IN_A"); ID_A=$(patient_id "$IN_A")
EHR_B=$(ehr_id "$IN_B"); ID_B=$(patient_id "$IN_B")
[ -n "$EHR_A" ] && [ -n "$ID_A" ] || fail "tenants: the patient in org-a has no EHR: $IN_A"
[ -n "$EHR_B" ] && [ -n "$ID_B" ] || fail "tenants: the patient in org-b has no EHR: $IN_B"
[ "$EHR_A" != "$EHR_B" ] || fail "tenants: the same person got one EHR in two tenants"
RECORD_A=$(record "$EHR_SYSTEM" "$EHR_A")
RECORD_B=$(record "$SECOND_EHR_SYSTEM" "$EHR_B")
grep -qF "/org-a/Patient|$ID_A\"" <<< "$RECORD_A" || fail "tenants: org-a's EHR is not reported under org-a: $RECORD_A"
grep -qF "/org-b/Patient|$ID_B\"" <<< "$RECORD_B" || fail "tenants: org-b's EHR is not reported under org-b: $RECORD_B"
ok "tenants: the same person in two tenants has two EHRs and two records in the PIX manager"

UPDATED=$(body_of "$IN_B")
UPDATED=$(in_tenant PUT "org-b/Patient/$ID_B" "${UPDATED/\"2001\"/\"2002\"}")
[ "$(status_of "$UPDATED")" = 200 ] || fail "tenants: correcting the person number in org-b failed: $UPDATED"
grep -qF "$PERSON_SYSTEM|2002" <<< "$(record "$SECOND_EHR_SYSTEM" "$EHR_B")" || fail "tenants: org-b's corrected number is not reported"
[ "$(record "$EHR_SYSTEM" "$EHR_A")" = "$RECORD_A" ] || fail "tenants: an update in org-b changed org-a's record"
[ "$(curl -s http://localhost:4081/records | grep -o '/ehr-id|[^"]*": \[' | wc -l)" = 2 ] || fail "tenants: an update in org-b added a record"
ok "tenants: an update in one tenant reports nothing of the other"

# org-b has report-demographics: false
GOT=$(demographics "$EHR_SYSTEM" "$(ehr_id "$(in_tenant POST org-a/Patient "$(named 2004 Testpatient)")")")
[ "$GOT" = "$EXPECTED" ] || fail "tenants: from org-a the PIX manager got $GOT, expected $EXPECTED"
MASKED='{"name": [{"extension": [{"url": "http://hl7.org/fhir/StructureDefinition/data-absent-reason", "valueCode": "masked"}]}]}'
GOT=$(demographics "$SECOND_EHR_SYSTEM" "$(ehr_id "$(in_tenant POST org-b/Patient "$(named 2004 Testpatient)")")")
[ "$GOT" = "$MASKED" ] || fail "tenants: from org-b the PIX manager got $GOT, expected $MASKED"
ok "tenants: one tenant reports names, the other masks them"

BEFORE=$(ehr_count)
for WHERE in "org-b local" "DEFAULT second"; do
    REFUSED=$(in_tenant POST "${WHERE% *}/Patient" "$(person 2003)" -H "X-OpenEhrCdr: ${WHERE#* }")
    [ "$(status_of "$REFUSED")" = 400 ] || fail "tenants: a patient in ${WHERE% *} with CDR '${WHERE#* }' was not refused: $REFUSED"
done
[ "$(ehr_count)" = "$BEFORE" ] || fail "tenants: a refused patient got an EHR"
LEFT=$(in_tenant GET "org-b/Patient?identifier=2003&_summary=count" '' -H 'Cache-Control: no-cache')
grep -q '"total":0' <<< "$LEFT" || fail "tenants: a refused patient was stored: $LEFT"
ok "tenants: the CDR of another tenant, and a tenant without configuration, are refused"

STORED=$(in_tenant POST org-b "$(allergy "$ID_B")")
[ "$(status_of "$STORED")" = 201 ] || fail "tenants: storing an allergy in org-b failed: $STORED"
[ "$(compositions "$EHR_B")" = 1 ] || fail "tenants: the allergy is not in org-b's EHR"
STATUS=$(status_of "$(in_tenant POST org-b "$(allergy "$ID_B")" -H 'X-OpenEhrCdr: local')")
[ "$STATUS" = 400 ] || fail "tenants: storing in the CDR of another tenant answered $STATUS, expected 400"
STATUS=$(status_of "$(in_tenant POST org-a "$(allergy "$ID_B")")")
[ "$STATUS" -ge 400 ] || fail "tenants: storing for a patient of another tenant answered $STATUS"
[ "$(compositions "$EHR_A") $(compositions "$EHR_B")" = "0 1" ] || fail "tenants: a refused allergy was stored"
ok "tenants: openEHR data is stored in the EHR of the tenant only"

FOUND=$(in_tenant GET "org-b/AllergyIntolerance?patient=$ID_B" '')
grep -qF "\"reference\":\"Patient/$ID_B\"" <<< "$FOUND" || fail "tenants: org-b does not find its allergy: $FOUND"
SUMMARY=$(in_tenant GET "org-b/Patient/$ID_B/\$summary" '')
[ "$(status_of "$SUMMARY")" = 200 ] || fail "tenants: \$summary failed in org-b: $SUMMARY"
grep -q '"resourceType":"AllergyIntolerance"' <<< "$SUMMARY" || fail "tenants: org-b's allergy is not in its \$summary: $SUMMARY"
for READ in "AllergyIntolerance?patient=$ID_B" "Patient/$ID_B/\$summary"; do
    STATUS=$(status_of "$(in_tenant GET "org-a/$READ" '')")
    [ "$STATUS" -ge 400 ] || fail "tenants: org-a reads org-b's patient, $READ answered $STATUS"
done
ok "tenants: a query and \$summary find the data in its own tenant only"

# ── Summary ───────────────────────────────────────────────────────────────────
echo ""
echo -e "${GREEN}${BOLD}=========================================================${RESET}"
echo -e "${GREEN}${BOLD}         Integration Tests: All Passed!                  ${RESET}"
echo -e "${GREEN}${BOLD}=========================================================${RESET}"
echo -e "${CYAN}  Collection: openFHIR HAPI Interceptor Tests${RESET}"
echo -e "${CYAN}  Covers:${RESET}"
echo -e "${CYAN}    • openFHIR state preparation (OPTs, models, contexts)${RESET}"
echo -e "${CYAN}    • Patient create R4 → EHR provisioned in EHRbase${RESET}"
echo -e "${CYAN}    • EHR identifier present on patient re-read${RESET}"
echo -e "${CYAN}    • AllergyIntolerance bundle → stored as openEHR composition${RESET}"
echo -e "${CYAN}    • FHIR query ← openEHR (AllergyIntolerance search)${RESET}"
echo -e "${CYAN}    • Patient reference injected on query results${RESET}"
echo -e "${CYAN}    • \$summary operation → IPS Bundle with Composition + AI${RESET}"
echo -e "${CYAN}    • \$summary with X-OpenEhrCdr: fhir → HAPI's own IPS of its stored data${RESET}"
echo -e "${CYAN}    • Central PIX manager: EHRs reported and looked up, none created while it is down${RESET}"
echo -e "${CYAN}    • Names, birth date and gender reported to the PIX manager, or masked${RESET}"
echo -e "${CYAN}    • HAPI tenants: each with its own EHRs, PIX records, CDR and openEHR data${RESET}"
echo -e "${GREEN}${BOLD}=========================================================${RESET}"
