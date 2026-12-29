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

BEFORE=$(ehr_count)
docker compose stop -t 1 pix-manager
STATUS=$(create_patient 1002 | tail -n1)
[ "$STATUS" = 500 ] || fail "pixm: patient create with the PIX manager down answered $STATUS, expected 500"
[ "$(ehr_count)" = "$BEFORE" ] || fail "pixm: an EHR was created with the PIX manager down"
ok "pixm: no EHR is created while the PIX manager is down"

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
echo -e "${GREEN}${BOLD}=========================================================${RESET}"
