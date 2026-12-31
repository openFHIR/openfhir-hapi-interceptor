# Changelog

All notable changes to the openFHIR HAPI Interceptor are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

Each release states the **HAPI FHIR version** the interceptor is built against and the
**openFHIR version** it requires. The interceptor is a HAPI plugin, so the HAPI major/minor
line it is compiled against is the one it is supported on.

<!-- Add entries for unreleased work under the "Unreleased" heading below.
     The release workflow renames this heading to the version being released and
     opens a fresh, empty "Unreleased" section in its place. -->


## [Unreleased]

## [2.2.0] - 2026-12-31

- **HAPI FHIR:** 8.4.0

### Added

- `interceptor.tenants`: support for HAPI tenants (`hapi.fhir.partitioning.request_tenant_partitioning_mode: true`). Each
  tenant has its own CDRs, and in `pixm` mode its own identity towards the PIX manager, or a PIX manager of its own. What
  a tenant leaves out of its `pix` is taken from `interceptor.pix`. Before, creating a Patient in a tenant failed with a
  `500` (`HAPI-1319`).
  - A request uses the CDRs of its tenant only. Without `X-OpenEhrCdr` that is the tenant's first CDR; the name of any
    other CDR is a `400`.
  - In a tenant that isn't in `interceptor.tenants`, creating or updating a Patient, and storing, querying or summarising
    openEHR data, is a `400`. That includes `DEFAULT`.
  - HAPI's background jobs, such as bulk `$import` and an asynchronous `$hapi.fhir.merge`, can't write Patients in a
    tenant.

### Changed

- **In `pixm` mode, the PIX manager now gets the names, birth date and gender of Patients.** Before, it got identifiers
  only. To keep it that way, set `interceptor.pix.report-demographics: false` before you upgrade; a tenant can have its own
  value. The name is then reported without a value, as `masked`.
  - Patients from before the upgrade are reported with their name the next time one of these, or a reported identifier,
    changes.
  - Changing a name, birth date or gender now needs the PIX manager. If it can't be reported, the update is rejected, as
    was already the case for a reported identifier.
- In `pixm` mode, two registrations of one person without a reported identifier in common, which the PIX manager links by
  name for example, each keep their own EHR, as long as its EHR ID stays on the Patient. The README has the limits, under
  *Patient identity*.
  - If the PIX manager knows several EHRs in one CDR, the one on the Patient is used, or the only one that isn't on the other
    Patient. Before, every request for both Patients failed (#8).
  - A change to one Patient is no longer reported for an EHR that is on the other, which made the PIX manager lose it (#9).
- The `Dockerfile` is based on HAPI 8.4.0, the version that the interceptor is built against. It was 8.2.0.
- With tenants turned on in HAPI, the server doesn't start until `interceptor.tenants` is configured. This changes nothing for
  a server without tenants.

## [2.1.0] - 2026-12-30

- **HAPI FHIR:** 8.4.0

### Added

- `interceptor.pix.mode: pixm` looks EHR IDs up in a central IHE PIXm patient identifier manager and reports every EHR
  there, so that other systems can find a patient's EHRs too. The default, `local`, keeps them on the Patient in HAPI
  as before.
- In `pixm` mode, a corrected patient identifier is reported for all of the Patient's EHRs. If one of the reports fails,
  the update is rejected and the old identifier is reported again.
- `ehrIdSystem` in the CDR registry file: the identifier system of a CDR's EHR IDs in the PIX manager.

### Changed

- Creating a Patient with the same CDR more than once in `X-OpenEhrCdr` creates one EHR there, not one per mention.

### Fixed

- Creating a Patient that already has an EHR ID for the same CDR replaces that ID. Before, the Patient had both, and data
  was stored in the EHR it came with.

## [2.0.2] - 2026-12-15

- **HAPI FHIR:** 8.4.0

### Changed

- `$summary` with the header `X-OpenEhrCdr: fhir` returns HAPI's own IPS of the data stored in HAPI, built by HAPI's
  IPS generator (`hapi.fhir.ips_enabled: true`; `501` without it), instead of querying the first openEHR CDR.

### Fixed

- The CDR registry file (`interceptor.cdrs-config-file`) no longer fails to load when an entry has a key the
  interceptor does not know, such as `endpointType`; such keys are ignored.

## [2.0.1] - 2026-11-19

- **HAPI FHIR:** 8.4.0

### Added

- `$summary` fetches the whole summary with one AQL when openFHIR has one configured for it (a `_query` with rule
  `$summary` in the IPS template's context), instead of querying each IPS section; without one, or when it finds
  nothing, it behaves as before. With it, the whole composition is mapped: the per-section filters (confirmed
  Conditions, laboratory and vital-sign Observations) do not apply.

## [2.0.0] - 2026-09-04

- **HAPI FHIR:** 8.4.0

- **HAPI FHIR:** 8.4.0
- **Requires openFHIR:** >= 3.0.0

### Changed

- **BREAKING:** the interceptor now targets openFHIR >= 3.0.0 and uses the `$tofhir` /
  `$toopenehr` FHIR operations introduced there. Deployments on openFHIR < 3.0.0 must stay
  on the `1.x` line.
- Query and `$summary` behaviour reworked to follow the new openFHIR `toaql` translation flow.
- The `$summary` operation is no longer hard-wired to the International Patient Summary
  openEHR template; the template ID is configurable via `interceptor.ips.template-id`.
- Upgraded the HAPI FHIR dependency line to 8.4.0.
- The openFHIR image used by the integration stack is pinned to a version tag and can be
  overridden with `OPENFHIR_IMAGE_TAG` (e.g. `OPENFHIR_IMAGE_TAG=build ./tests/test.sh`).
  
### Added

- Additional IPS sections beyond Allergies and Conditions.
- Unit tests covering the openFHIR client, query filtering and summary generation.
- The end-to-end integration suite (`tests/test.sh`) now runs in CI on every pull request to
  `main` and is a hard gate on the release workflow — nothing is tagged or published unless it
  passes. Newman results are exported as JUnit XML and, on failure, container logs are captured
  before the stack is torn down.

## [1.1.0] - 2026-05-26

- **HAPI FHIR:** 8.2.0
- **Requires openFHIR:** < 3.0.0

### Added

- Generalised facade implementation, no longer IPS specific.

### Changed

- Documentation and logo updates; Apache 2.0 license badge and a link to the
  [openFHIR Firely plugin](https://github.com/openFHIR/openfhir-firely-plugin).

## [1.0.0] - 2026-05-06

- **HAPI FHIR:** 8.2.0
- **Requires openFHIR:** < 3.0.0

### Added

- Initial release: HAPI FHIR interceptor routing clinical data between FHIR clients and an
  openEHR CDR via openFHIR.
- Store flow: FHIR resources matching a configured profile list are converted to openEHR
  Compositions and written straight to the CDR.
- Query flow: matching FHIR searches are translated to AQL, executed against the CDR and
  converted back to FHIR.
- `GET /fhir/Patient/{id}/$summary` operation returning an International Patient Summary
  Bundle assembled from the CDR.

[Unreleased]: https://github.com/openFHIR/openfhir-hapi-interceptor/compare/2.2.0...HEAD
[2.2.0]: https://github.com/openFHIR/openfhir-hapi-interceptor/compare/2.1.0...2.2.0
[2.1.0]: https://github.com/openFHIR/openfhir-hapi-interceptor/compare/2.0.2...2.1.0
[2.0.2]: https://github.com/openFHIR/openfhir-hapi-interceptor/compare/2.0.1...2.0.2
[2.0.1]: https://github.com/openFHIR/openfhir-hapi-interceptor/compare/2.0.0...2.0.1
[2.0.0]: https://github.com/openFHIR/openfhir-hapi-interceptor/compare/1.1.0...2.0.0
[1.1.0]: https://github.com/openFHIR/openfhir-hapi-interceptor/compare/1.0.0...1.1.0
[1.0.0]: https://github.com/openFHIR/openfhir-hapi-interceptor/releases/tag/1.0.0
