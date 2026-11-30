# AGENTS.md — Medical Management System

Project rules for AI coding agents working in this repository. Keep changes minimal, verified, and aligned with the boundaries below.

## 1. System Overview & Boundaries

HIPAA / 21 CFR Part 11 / ONC USCDI / FHIR R4 compliant medical practice management system with a human-in-the-loop AI patient messaging draft pipeline.

| Directory | Stack | Responsibility |
|---|---|---|
| `medical-server/` | Java 17, Spring Boot 3.4, Spring Data JPA, HAPI FHIR 7.4, MySQL 8 / H2, Redis / Redisson | Single authoritative monolith: auth, business data, encryption, audit chain, message publication, AI run dispatch & staff review. |
| `medical-web/` | React 18, TypeScript, Vite 5, CSS Modules, Axios, TanStack Query, Vitest, ESLint | Staff portal (`StaffLayout`) and patient portal (`PatientLayout`). No AI review queue UI exists yet. |
| `medical-agent/` | Python 3.12, FastAPI, Pydantic v2, LangGraph, SQLite/Postgres checkpoints, DeepSeek / Mock | Stateless-DB AI worker: validation, safety classification, approved-KB retrieval, read-only appointment tool, draft + validation callback. |
| `contracts/agent/v1/` | JSON Schema + fixtures | Cross-language contract generated from Pydantic models and checked by both Java and Python drift tests. |

**Current operational boundaries (do not misrepresent or silently cross):**
- Synthetic data only — no real PHI, no BAA, no production LLM terms.
- Single-instance design (audit hash chain serialization, SQLite checkpoints, H2 local dev DB); real MySQL/PostgreSQL migration and multi-instance concurrency are deferred.
- Staff approval is the **only** publication path for AI drafts; the AI never publishes directly to patients.

## 2. Tech Stack & Explicit Exclusions

**DO NOT introduce:**
- MyBatis / MyBatis-Plus (Spring Data JPA is the sole ORM).
- Spring Cloud / microservices (backend remains a monolith; `medical-agent/` is the only sidecar worker).
- gRPC or GraphQL (REST JSON + FHIR R4 + SSE only).
- Elasticsearch, MongoDB, Neo4j, or message queues (RabbitMQ, Kafka, RocketMQ) unless explicitly approved.
- MapStruct, ModelMapper, or other object-mapping libraries (DTOs own `fromEntity()` / `toEntity()`).
- Apache Shiro (Spring Security is the sole auth framework).
- Self-issued staff JWTs in `prod` (production staff tokens validate against external IdP JWKS; patient/emergency/refresh tokens are locally signed HS256 with a separate key).
- Speculative ("just in case") dependencies in Maven, npm, or Python.

## 3. Architecture & Dependency Boundaries

### Backend (`medical-server/`)
- Every business module lives under `com.example.medical.module.<name>/` with uniform layout: `controller/`, `service/`, `repository/`, `entity/`, `dto/` (`chat/` also owns `agent/` and `event/`).
- `common/` and `security/` are the shared kernel and **must never import `module.*`**. Invert cross-cutting reads via interfaces in `common/security` or `common/lookup` (`DoctorPatientScopeProvider`, `AccountRevocationCheck`, `PatientLookup`, `StaffLookup`, `ClinicalMeasureReader`).
- **A module must never import another module's `repository` or `entity` package**, and the module import graph must have **no cycles**. Status enums (e.g., `BillClaimStatus`, `AppointmentStatus`) are the sole deliberate exception. Cross module boundaries via `common/lookup` interfaces (reads) or the owning module's service/DTOs (writes/portal views).
- All rules above are enforced by `LayeringGuardTest` with no allowlist — both `import` and fully-qualified references fail the build.

### Service-to-Service AI Boundary (`medical-server/` ↔ `medical-agent/`)
- `medical-agent/` receives **no database credentials** and calls Java only over `/api/v1/internal/agent/**`.
- Credentials are directional and distinct: Java sends `AGENT_OUTBOUND_TOKEN` (`MEDICAL_AGENT_INBOUND_TOKEN` on Python); Python calls back with `MEDICAL_AGENT_OUTBOUND_TOKEN` (`AGENT_INBOUND_TOKEN` on Java, empty = deny all) plus a per-attempt capability token.
- Whenever Pydantic wire models change, regenerate contracts before running tests:
  ```bash
  cd medical-agent && .venv/bin/python scripts/export_contracts.py
  ```

## 4. Backend Rules (`medical-server/`)

- **Controllers**: `@RestController`, `@RequestMapping("/api/v1/<module>")`, `@RequiredArgsConstructor`. Every endpoint requires `@PreAuthorize(...)` (unless explicitly public). Validate bodies with `@Valid`. Return `Result<T>` or `Result<PageResult<T>>` — never raw entities or bare strings. Controllers throw, never catch (`GlobalExceptionHandler` handles `BusinessException(ResultCode.X, msg)`).
- **Services**: `@Transactional` on write paths; `@Auditable(module, action)` on CUD / PHI access; enforce patient ownership (`resource.getPatientId().equals(loginUser.getUserId())`) on patient-owned endpoints. Never cache decrypted ePHI in Redis.
- **DTOs**: Live inside each module's `dto/` package. Encapsulate `fromEntity()` / `toEntity()` inside DTO classes — never scatter conversion logic in controllers or services.
- **Entities & DB**: Extend `BaseEntity` (`id`, `create_time`, `update_time`, `is_deleted`, `@Version`) with `@SQLDelete` and `@SQLRestriction("is_deleted = 0")` (exception: seed-only reference tables managed by `DataInitializer`). Encrypt PHI fields with `@Convert(converter = AesAttributeConverter.class)` (AES-256-GCM) rather than manual service wrappers. Audit logs are immutable (SHA-256 hash chain + `archived` flag, never `DELETE`).
- **Schema & Profiles**: An explicit `SPRING_PROFILES_ACTIVE` (`h2` | `dev` | `prod`) is required — no default. `ProdGuard` enforces prod secrets and key separation (`JWT_SIGNING_KEY` independent from `AES_KEY`); `app.security.dev-mode: true` must never auto-detect. Any edit to `src/main/resources/sql/schema.sql` must bump `DevSchemaGuard.SCHEMA_VERSION` (and add an upgrade step if altering an existing table) in the same commit.
- **Pagination**: Enforce server page bounds via `common/base/Pages.java` (cap `size <= 200`).

## 5. Frontend Rules (`medical-web/`)

- **Runtime**: Node `>=20.9` (`medical-web/.nvmrc`). Run Vite on port `5173` (default CORS origin) or pass `CORS_ORIGINS` to backend. If stale Vite cache hides edits, kill all Vite processes and restart with `--force`.
- **API Clients**: Both `src/api/request.ts` (staff `token`) and `src/api/patientRequest.ts` (patient `patientToken`) are created by `src/api/createClient.ts` and unwrap `Result<T>` automatically. Consume resolved payloads directly — never access `r.data.data` except in the two pre-auth login views that call bare `axios`. Shared client behavior (refresh, error mapping, blob handling) belongs in `createClient.ts`.
- **Falsy Safety (CRITICAL)**: Never use `||` on values where `0` or `false` is valid. Use `!= null` for numeric checks, `?? '-'` / `?? ''` for display/form fallbacks, and `x !== '' ? Number(x) : null` for numeric inputs.
- **State & Error Handling**: Use functional updates `setForm(prev => ...)` inside async callbacks to prevent stale closures. Never swallow errors with empty `.catch(() => {})`. Both staff and patient logout must clear their tokens.
- **UI Conventions**: Reuse `shared.module.css` (`../shared.module.css` for staff, `../../shared.module.css` for patient), stop propagation on modal inner containers (`onClick={e => e.stopPropagation()}`), respect `size <= 200` on dropdown fetches (`getPatientPage({ page: 1, size: 200 })`).

## 6. AI Agent Rules (`medical-agent/`)

- **Environment**: Python 3.12 (`medical-agent/.venv`), strict `mypy` over `src/`, `ruff` lint, `pytest`.
- **Graph (`src/medical_agent/graph/builder.py`)**: `validate_content → classify_message → retrieve_evidence → [read_appointment] → draft_reply → submit_result`, with persistent checkpoints (SQLite locally; Postgres optional in deployment).
- **Safety Invariants**:
  - Classification is **rule-first with a model judgment layer**; deterministic rules win on escalation.
  - Clinical red flags or prompt-injection matches must set `requires_clinician`, emit a routing summary with **no adopted policy citations**, and trigger **zero** tool calls.
  - Tools are strictly **read-only** and derive patient identity from the run context, never from model output.
- **Privacy & Telemetry**: Traces and logs must carry metadata only (e.g., `run_id`, node names, timings) — never message text, PHI, or sensitive canaries.
- **KB & Evals**: Policy documents in `medical-agent/kb/` are synthetic and tracked by SHA-256 in `kb/manifest.json`. Never tune rules, prompts, or retrieval against the `held_out` split. Any live-model eval (`--provider deepseek`) must specify hard caps (`--max-requests`, `--max-usd`, `--price-per-request-usd`).

## 7. Testing, Verification & Live Probing

### Test-First Rule
- New observable features are built **test-first**: name the test class(es) and assertions in the plan, write the failing test first, observe the expected failure, then make it pass. Record the red state in `docs/ROADMAP.md`.
- Keep tests focused: happy path + key edge case + failure mode. Backend integration tests extend `IntegrationTestSupport` and authenticate per class (`@BeforeAll`), never in a suite-wide static.

### Pre-Commit Verification Commands
```bash
# Backend (ALWAYS use `clean` — Surefire keeps stale reports without it)
cd medical-server && mvn clean verify

# Frontend (ESLint recurring-bug rules + tsc --noEmit + Vitest + build)
cd medical-web && npm run check && npm test && npm run build

# AI agent (tests + lint + strict types + deterministic eval regression)
cd medical-agent && .venv/bin/python -m pytest && .venv/bin/ruff check . && .venv/bin/mypy
cd medical-agent && PYTHONPATH=src .venv/bin/python evals/run.py

# Two-process Java ↔ Python E2E (when touching dispatch/contracts/worker)
cd medical-server && mvn -Dtest=AgentEndToEndIntegrationTest -Dagent.e2e=true test
```

### Live Probing Order (CRITICAL)
- `mvn spring-boot:run` loads classes lazily from `target/classes`; rebuilding under a running JVM produces a half-old/half-new process, and `mvn clean` deletes classes under it.
- Always follow: **edit → stop instance → `mvn clean verify` → start → probe**.
- Confirm the probe hits the newly started process (fresh boot log + port). Only one JVM can write a given H2 file; if H2 opens read-only (default path `~/.medical-dev/data/medical_dev`), check directory write permissions or override with `H2_DB_PATH`.

## 8. Workflow, Coding & Documentation Discipline

- **Plan → Implement → Review**:
  - **Plan** (main context, no code edits): trace every UI field → API payload → backend validation, list files and docs to update, name failing tests first, state execution order and risks.
  - **Implement**: minimal, targeted edits; no proactive boilerplate; prefer three clear lines over premature abstraction; no comments/docstrings on self-explanatory code (comment only non-obvious WHY).
  - **Review** (main context, read-only): check auth/RBAC, ownership, PHI encryption, `@Auditable`, `@Transactional`, DTO placement, falsy safety, error states, layering/contracts, and recurring bug patterns.
- **Git**: Do not `git init` or `git commit` unless explicitly asked. Use small, focused commits with English present-tense messages.
- **Documentation Sync**:
  - Update `docs/ROADMAP.md` after every completed feature/round (summary, changed files, red-state + verification evidence).
  - Update `docs/API-LAYOUT.md` on any API, auth role, or payload change.
  - Commit doc updates together with the code they describe.
- **Reference Docs**: Read `docs/DEMO.md` (reproducible AI demo & evidence), `docs/API-LAYOUT.md` (endpoints), `docs/backend-architecture-explained.md` (backend deep dive), `docs/MIRTH-CONNECT-INTEGRATION.md` (HL7 adapter), and `CLAUDE.md` (legacy Claude-specific role checklist) when deeper context is needed.
