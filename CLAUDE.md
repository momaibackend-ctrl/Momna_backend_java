# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

Java 25 / Spring Boot 4 backend for Momna, ported from the Kotlin/Ktor backend (`AICorn-Rocket-Group/momna-backend`, kept as the reference). The port preserves externally observable behaviour (HTTP API, DB semantics, module boundaries, privacy/safety rules, flow definitions), not Kotlin syntax. Stack: Spring MVC + Security, JPA/Hibernate (`ddl-auto: validate`), PostgreSQL, Liquibase, Redis via Lettuce (optional), S3-compatible storage (optional), jqwik, Testcontainers.

`docs/handoff/backend-handoff-2026-12.md` is the most complete description of current state, test coverage, calendar integration points and Product decisions. Read it before non-trivial work.

## Commands

```bash
./gradlew clean test bootJar              # full build, same as CI
./gradlew test --tests '*SomeTest'        # one test class
./gradlew test --tests '*SomeTest.method' # one test method
./gradlew bootRun                         # needs DATABASE_URL / DATABASE_USER / DATABASE_PASSWORD (see .env.example)
```

- The `*HttpE2eTest` classes in `src/test/java/com/momna/integration` use Testcontainers (PostgreSQL 16) and need a running Docker. Without Docker they fail with `initializationError`, which is an environment problem, not a code failure.
- CI (`.github/workflows/ci.yml`) also builds the Docker image, starts the jar against PostgreSQL with `MOMNA_REDIS_ENABLED=false` and `MOMNA_OBJECT_STORAGE_ENABLED=false`, and runs both Postman collections in `postman/` with newman.
- jqwik property tests run with fixed seeds; `.jqwik-database` is committed.

## Architecture

Package root `com.momna`:

- `modules/<name>/` holds product modules, layered as `api` (controllers), `application` (services), `domain`, `infrastructure` (JPA entities/repositories). Fully implemented: auth, profile, lifecycle, billing, flow (Universal Flow Engine and onboarding), checkin, medicalsafety, myday, content. Modules with only a `contract` package (agent, calendar, couple, diary, medical, myworld, onboarding, scanner) are integration boundaries carried over from Kotlin, not implementations. `modules/integration` is the registry of those cross-module contracts.
- `core/` holds the shared domain platforms: `context` (context snapshots and purpose policies), `fields` (the versioned canonical field registry that onboarding answers must use), `privacy` (policy service, access guards, data lifecycle export/deletion/retention).
- `platform/` holds infrastructure services: ai (gateway and safety gating), audit, cache/redis, database, featureflags, health, jobs, localization, notifications, observability, safety, security, storage/s3.
- `foundation/api` (service identity, health, account center), `security/` (bearer filter, `SecurityConfiguration`), `shared/api` (`ApiError`, `GlobalExceptionHandler`), `shared/outbox`, `config/` (`MomnaProperties` binds the `momna.*` keys in `application.yaml`).

Behaviour defined by data rather than code:

- Onboarding flows: `modules/flow/bootstrap/StandardFlowDefinitionCatalog` plus field registry rows from Liquibase.
- Check-in weighted-v3.1 definitions: `src/main/resources/checkin/`.
- Medical safety catalog v2.3 (routes, facts, texts, ER0): `src/main/resources/safety/*-v2.3.json`.
- My Day LLM prompts v1.4: `src/main/resources/myday/prompts/v1.4/`. Generation is off by default (`MOMNA_AI_MYDAY_ENABLED=false`); without a provider `POST /my-day/generate` returns 503.

## Contracts and the guard tests

The public HTTP behaviour is the contract. Specs live in `openapi.json`, `openapi-onboarding.json` and `openapi/*.{json,yaml}`; module contracts are in `contracts/*.json`; Postman collections are in `postman/`. Keep all of them in step with any API change.

- `CompleteApiOperationParityTest` and `ApiContractParityTest` check by reflection that every documented METHOD + path has a controller method, using a hardcoded controller list. A new controller must be added to those lists.
- `LiquibaseMigrationInventoryTest` checks that migrations are numbered `V00001..Vn` (five digits) without gaps, that `db.changelog-master.yaml` lists each exactly once in order with the file name as changeset id, and that no migration, `@Table` or SQL string in code names a schema.

## Rules

- The PostgreSQL schema is named in one place: `momna.database.schema` (env `DATABASE_SCHEMA`, default `momna`). It sets the connection `search_path`, Hibernate's default schema and where Liquibase keeps its tables; `DatabaseSchemaConfiguration` creates it before Liquibase runs. Migrations, entities and SQL in code never name a schema.
- Schema changes go in a new `src/main/resources/db/liquibase/sql/V<nnnnn>__name.sql`, numbered with exactly five digits so that name order is version order; the next one is `V00042__name.sql`. Add it to `db/changelog/db.changelog-master.yaml` as its own changeset whose `id` is the file name without `.sql`, with the same `logicalFilePath`. Short forms such as V25 in comments and docs mean `V00025`. Never edit an applied migration. Field registry changes are additive: bump `definition_version` and keep the old row (see V25, V31, V37, V39).
- Error responses use the `ErrorEnvelope` shape (`code`, `message`, `requestId`, optional `fieldErrors`) via `ApiError`. Never name a credential field in an error.
- Product decisions (handoff §5) that code must not break:
  - Safety informs, it does not triage. Add no new routes, urgency levels or derived signals without Product.
  - Absence never counts as "no": a skipped answer or missing record is not NO.
  - The 18+ rule lives only in `BirthYearPolicy` (birth year only; 18 is certain when `birthYear + 19 <= currentYear`).
  - Do not write medical or safety texts. Safety texts come from the catalog; Product approves the others.
- My Day calendar-fact field names and version strings (`myday.calendar-facts.v1`, `myday.phase-code.v1`) are part of the anonymous template cache key. Change them only deliberately.
