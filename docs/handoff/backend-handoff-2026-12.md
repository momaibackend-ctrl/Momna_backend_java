# Backend handoff — Core, onboarding, Check-in, My Day (December 2026)

For the backend developer who takes over `Momna_backend_java` and brings the calendar over from the sandbox.
State: `main` at `b694686` (PR #57). Full CI on that commit: run
[46736274110](https://github.com/momaibackend-ctrl/Momna_backend_java/actions/runs/46736274110) — 268 JUnit tests
passed, 0 failed, 0 skipped; Postman: 7 requests / 15 assertions (core foundation) and 54 requests / 108 assertions
(security boundaries), 0 failed.

Qira: MOMNA-1145 (safety status), MOMNA-1146 (Product decisions, safety scope), MOMNA-1334 (pre-launch list),
MOMNA-1365 / MOMNA-1035 (calendar).

## 1. What is implemented

### Core
- **Auth and sessions:** email code, Google/Apple exchange, refresh rotation with reuse revocation, logout.
- **Profile and consents:** CORE-BE-05, including `birthYear` since #57.
- **Lifecycle:** seven periods, substages, contexts, history.
- **Billing and entitlements.**
- **Canonical field registry:** versioned, with provenance.
- **Context platform, content, notifications, data lifecycle, audit, feature flags.**
- **Common error envelope:** a credential field is never named in an error.

PRs: #1 (Kotlin → Java), #2, #7, #8, #11, #32, #33, #34, #57.

Contract: `openapi.json`. Every documented path and method has a controller; `CompleteApiOperationParityTest` checks this.

### Onboarding (Universal Flow Engine)
- **Lifecycle router v3 and seven period onboardings,** served step by step: `currentStep` with `options`, `exclusiveOptions`, `perChild` and so on.
- **Answers:** idempotent, revision-checked, skip/back/change. Answers that no longer apply are invalidated by the server.
- **Field registry codes:** answers must use them (422 `INVALID_FIELD_VALUE`).
- **Router confirmation:** confirms the period, carries the router answers into the next onboarding, and records the birth year in the profile.

PRs: #9, #12–#15, #17–#22, #41, #42, #49–#52, #54, #55, #57.

Contracts:
- `openapi/onboarding-public-v1.json`, `openapi-onboarding.json`;
- `contracts/onboarding-mobile-mapping.json` and `docs/api/onboarding-mobile-mapping.md` — app screen → `fieldId`, label → code.

### Check-in
- **Sessions:** morning and evening Check-in for seven periods, on the weighted-v3.1 definitions. Each session goes draft → submit → immutable final state; it auto-finalizes when its window closes.
- **Safety, catalog v2.3:**
  - 28 routes, 53 facts;
  - direct entry at state 2, pauses (L13), fact-by-fact questions, QM checklist, BP1;
  - global entries: ER0 «I feel very unwell now», the postpartum WB1 card, calendar signals;
  - `/routes/{routeId}/skip` for «Not now»;
  - R18 «Not now» / «Not sure» (`NOT_ANSWERED`, PM1-H);
  - the «After sex» age gate.

PRs: #10, #16, #20, #23, #24, #26, #28, #35, #36, #46, #47, #56, #57.

Contracts:
- `openapi/checkin-public-v1.yaml`, `openapi/medical-safety-public-v1.yaml`;
- `docs/checkin-medical-safety-v2.2.md`, which includes the «Catalog v2.3» section;
- the full catalog: `docs/safety/MOMNA_Unified_Medical_Safety_Catalog_v2.3_RU_EN.md`, resources `src/main/resources/safety/*-v2.3.json`.

### My Day
- **The day itself:** one durable day per user and local date, card progress, and one generation per day. Another user's day is never served.
- **Template:** an anonymous `MyDayTemplateKey` with overlays. Every overlay has a source: onboarding, Check-in, calendar facts or safety.
- **Texts:** every text of the screens comes from the server, for all 7 periods.
- **Health line:** `healthNote`, one health rule for every period.
- **LLM generation:** prompts v1.4 through an OpenAI-compatible provider: the 9 cards and the «WHAT MOMNA SEES TODAY» brief (`todayBrief`) in one call. Output is validated; the template cache is anonymous; there is a cost ledger.

PRs: #37–#40, #43–#45, #48, #53.

Docs: `docs/myday/generation-runtime.md`, `docs/myday/Momna-MyDay-LLM-Spec-All7-Periods-v1.2.md`.

## 2. Migrations

> **Update, 10.12.2026:** the migrations no longer name a schema, and the databases were recreated. The schema is set
> only by `DATABASE_SCHEMA` (default `momna`), which the application creates and which also holds Liquibase's own
> tables.
>
> **Update, 14.12.2026:** the migration baseline was rebuilt for databases created from scratch. The two inert
> migrations (the old V1, which used to create the schema, and the old V8, an empty timeline placeholder) were removed
> and the rest renumbered: the old V2–V7 are now V1–V6, the old V9–V43 are now V7–V41. Files are numbered with five
> digits (`V00001__...`), so name order is version order, and each changeset id is its file name. Short forms in this
> document and in comments (V25, V39) mean `V00025`, `V00039`. A database migrated before this change cannot be
> upgraded; recreate it.

Liquibase applies them on start-up through `src/main/resources/db/changelog/db.changelog-master.yaml`, in file order:
`V00001` → `V00041`, one changeset each, id = file name. `spring.jpa.hibernate.ddl-auto=validate`. Never edit an
applied file; add the next `V00042`.

`LiquibaseMigrationInventoryTest` checks that file names carry five-digit versions running from 1 without gaps, that the changelog lists each file
once, in order, with the file name as changeset id, and that no migration, entity or SQL in code names a schema.

Field registry changes are additive and versioned (V25): a changed field gets the next `definition_version`, and
the old version stays in `canonical_field_definition_versions`. Examples: V31, V37, V39.

| Range | Area |
|---|---|
| V1–V14 | Core schema: platform jobs, objects, identity/profile, lifecycle, field registry, flow engine, context, content, notifications, data lifecycle, audit, flags, flow indexes |
| V15–V25, V31, V32, V35–V37, V39 | Onboarding field registry: router, seven periods, structured types, versioned registry, feeding, behavior choices, exclusive answers, time since birth |
| V26, V27 | Auth sessions, billing |
| V28, V33, V34 | Check-in persistence; medical safety route states and global entries |
| V29, V30, V38 | My Day: durable day, shared cache removal, template cache and AI cost ledger |
| V40 | `user_profiles.birth_year`, field `profile.birth_year` |
| V41 | `my_days.today_brief` (My Day prompts v1.3) |

Your calendar migrations start at `V00042`.

## 3. Tests

| Command | What runs |
|---|---|
| `./gradlew clean test` | Everything: unit, jqwik properties, contract tests, HTTP E2E (Testcontainers PostgreSQL 16 — needs Docker) |
| `./gradlew test --tests '*SomeTest'` | One class |
| CI (`.github/workflows/*.yml`) | `clean test bootJar`, Docker image build, then the jar against PostgreSQL with both Postman collections (newman) |

The log names every test with its status (`testLogging` in `build.gradle`). Without Docker the three `*HttpE2eTest`
classes fail at start-up (`initializationError`); that is not a code failure.

Coverage on `b694686` (number of tests):

| Area | Tests |
|---|---|
| Core | 12 unit/contract (`ErrorEnvelopeTest`, `ApiContractParityTest`, `CompleteApiOperationParityTest`, `LiquibaseMigrationInventoryTest`, `BirthYearPolicyPropertyTest`) + 2 HTTP E2E (sign-in/refresh/reuse; profile/consent/billing) |
| Onboarding | 31 unit/contract (`FlowAnswerSpecTest`, `StandardFlowDefinitionCatalogTest`, `FlowConditionEvaluatorTest`, Kotlin parity, mapping contract, `BirthYearAnswersTest`) + 15 HTTP E2E (router, all seven onboardings, skip/back/change, replay, stale revision, invalidation) |
| Check-in and safety | 38 Check-in (state properties, scoring, definitions, texts, route catalog) + 78 safety (resolver, flow service, global entries, route state, R18 v2.3, catalog, properties) + 10 HTTP E2E |
| My Day | 63 unit/property (template key, overlays, plan rules, parser, prompts, LLM source, provider adapter, materialization) + 19 HTTP E2E (Check-in → My Day, safety → My Day, generation) |

Property-based tests (jqwik) cover:
- Check-in state transitions;
- safety invariants: an emergency is never lowered, all-NO gives nothing, R18;
- the My Day template key and plan rules;
- the age rule.

Each runs with a fixed seed.

## 4. What the calendar must give the others

Right now the repository has no calendar entries. Every consumer below works from onboarding dates, and none of them
treats a missing record as NO.

### My Day
`MyDayCalendarFacts` (`myday.calendar-facts.v1`, `myday.phase-code.v1`) gives:
- `cycleState`, one of `menstrual`, `follicular`, `fertile_window`, `luteal`, `uncertain`, `not_applicable`;
- `dayNumber` in the life mode;
- pregnancy `weekNumber` and `trimester`;
- postpartum `weekNumber`;
- `phaseCode`.

Today these come from onboarding only:
- the cycle: LMP fields `onboarding.menarche.last_period`, `onboarding.cycle.lmp`, `onboarding.planning.lmp`, `onboarding.perimenopause.lmp`. Cycle days 1–5 are menstrual. The Standard Days windows apply only to a regular cycle (adult, planning); anything else is `uncertain`;
- pregnancy: `onboarding.pregnancy.edd`, else `.lmp`, else `.gestational_weeks`;
- postpartum: `onboarding.postpartum.birth_date`, else `.time_since_birth_approx`.

Overlays that read these facts (`MyDayOverlayAdapter.CalendarFact`): `MENSTRUAL`, `FERTILE_WINDOW`, `LUTEAL`,
`PREGNANCY_WEEK_28_PLUS`, `POSTPARTUM_WEEKS_1_4`, `POSTPARTUM_AFTER_WEEK_6`, `WEEKDAY`, `WEEKLY`. Examples:
`teen_bleeding_now`, `adult_pms`.

**What the calendar should supply:** recorded period starts and bleeding days, so that `cycleState` comes from the
latest recorded start instead of the onboarding LMP. Keep these unchanged:
- the `uncertain` rule;
- the field names;
- the version strings, or bump them deliberately — they are part of the anonymous template key and the cache.

### Safety
The app sends `POST /api/v1/medical-safety/calendar/signals` after it saves an entry. Signals:

| Signal | Periods | Route → screen |
|---|---|---|
| `POSTCOITAL_BLEED` | menarche, cycle, planning, perimenopause | R3 / R4 / R28 / R20 → P |
| `BLEEDING_RECORDED` | menopause | R23 → MB1 |
| `PREGNANCY_VAGINAL_BLEED` | pregnancy | R9 → OB1 |

- `GET /api/v1/medical-safety/calendar/settings` → `afterSexToggle`. `POSTCOITAL_BLEED` without it → 422 `SAFETY_SIGNAL_NOT_APPLICABLE`.
- **If the calendar emits these signals server-side when an entry is saved,** keep:
  - the same signals and routes;
  - the age gate;
  - idempotency;
  - the shared-run rule: a global entry joins an open Check-in question of the same route.

### Check-in
Check-in does not read the calendar. It needs the lifecycle period and the profile timezone (`CheckinDayContextService`).

### Calendar entries already waiting
MOMNA-1365 (part of MOMNA-1035) covers two entries:
- the perimenopause bleeding intensity, Spotting / Light / Medium / Heavy, a plain entry with no safety signal;
- the menopause «Any bleeding or spotting today?» — the entry is stored; «yes» still sends `BLEEDING_RECORDED`.

## 5. Product decisions to keep when moving code

1. **Safety scope (01.12.2026, MOMNA-1146): Momna informs, it does not triage.**
   - What catalog v2.3 has stays.
   - No new routes, no new urgency levels, no new signals derived from calendar history (`D_BLEED_GT7`, `D_INTERMENSTRUAL` and the like).
   - Anything new goes to Product first.
   - A calendar entry such as bleeding intensity is content, not a safety signal.
2. **Catalog v2.3 (28.11.2026), R18 harm question:**
   - «Not now» → `NOT_ANSWERED`, H1, nothing for My Day, 3-day pause;
   - «Not sure» → the questions continue, then PM1-H (PM1 + the urgent-help link), PROMPT, 7-day pause;
   - all NO → 14 days;
   - ER0 is always available.
3. **Birth year and the 18 threshold (01.12.2026, MOMNA-1361):**
   - only the year is collected (router v3, `profile.birth_year`);
   - 18 is certain when `birthYear + 19 <= current year`; no year means nothing 18+;
   - one rule, `BirthYearPolicy`, serves both the calendar «After sex» toggle and the onboarding 18+ questions.
4. **Safety texts are owned by the catalog,** and onboarding/My Day texts are owned by the backend. Do not write medical texts; Product approves them.
5. **The design is the source of truth for screens.** Mapping changes follow Figma, not older exports.
6. **No absence as NO:** a skipped answer, a missing record or incomplete history is never treated as «no».

## 6. Known gaps

- **Calendar:** not in this repository by design. It comes from the sandbox: MOMNA-1035, MOMNA-1195, MOMNA-1365.
- **App not on Java yet:** sign-in and onboarding in the app still use the old backend / Supabase (MOMNA-1332, Dmitrii).
- **My Day LLM is off by default.**
  - `MOMNA_AI_MYDAY_ENABLED=false`. It needs `MOMNA_AI_BASE_URL` and `MOMNA_AI_API_KEY` (secret, never logged), plus optional `MOMNA_AI_MYDAY_MODEL` and `MOMNA_AI_TIMEOUT`.
  - Without them, `POST /my-day/generate` answers 503 `MY_DAY_GENERATION_TEMPORARILY_UNAVAILABLE` and stores nothing; there is no template-only path.
  - Prompts v1.4 (TodayBrief; Russian address by tone) are implemented (Product decisions 02.12.2026). Before `MOMNA_AI_MYDAY_ENABLED` is turned on, the four sample scenarios must be run through the real provider and compared with the samples approved by Product (MOMNA-989).
- **Before public launch** (MOMNA-1146, MOMNA-1334), safety is `CLINICAL_RELEASE_NOT_APPROVED`. Still open:
  - clinical review of thresholds, pauses and texts;
  - the PM2 protocol;
  - emergency and crisis numbers per country;
  - a signed offline ER0 pack;
  - consents for minors' data.
- **Provisional values** in the catalog policies:
  - the postpartum bleeding window falls back to EMERGENCY until approved;
  - blood pressure thresholds are marked provisional.
- **`profile.birth_date`** (full date) stays as a column and a field for history; new routers do not ask it.
