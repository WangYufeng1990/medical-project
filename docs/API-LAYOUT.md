# Medical Management System — Backend Layout & API Reference

## Tech Stack

| Layer | Technology |
|-------|-----------|
| Language | Java 17 |
| Framework | Spring Boot 3.4.1 |
| ORM | Spring Data JPA (Hibernate 6.x) |
| Database | MySQL 8.0 / H2 (dev) |
| Cache | Redis 7 (Redisson + Spring Cache) |
| Auth | Spring Boot OAuth2 Resource Server — issuer-routed: Okta JWKS (staff) + local HS256 (patient/emergency/refresh) |
| FHIR | HAPI FHIR R4 7.x |
| API Doc | Springdoc OpenAPI 2.7.0 |
| Util | Lombok |

## Directory Structure

```
src/main/java/com/example/medical/
├── MedicalApplication.java
├── common/
│   ├── audit/           AuditLogAspect, @Auditable annotation, AuditLog entity+repository
│   ├── base/            BaseEntity (id, createTime, updateTime, isDeleted), PageQuery, Pages (page bounds)
│   ├── config/          SecurityConfig, CacheConfig, JpaConfig,
│   │                    AesAttributeConverter, RateLimiterConfig, DataInitializer
│   ├── enums/           ResultCode (200, 400, 401, 403, 404, 409, 500)
│   ├── exception/       BusinessException, GlobalExceptionHandler (@RestControllerAdvice)
│   └── result/          Result<T>, PageResult<T> (total, size, current, records)
├── module/
│   ├── system/          users, roles, menus, auth (login/refresh/logout)
│   ├── patient/         patient CRUD, patient portal, FHIR case export, patient auth
│   ├── appointment/     appointment scheduling with conflict detection
│   ├── prescription/    prescriptions + items (CRUD) + CDS + ePrescribing
│   ├── billing/         bills + payment (claim lifecycle)
│   ├── chat/            patient-doctor messaging
│   ├── dashboard/       aggregate stats (JdbcTemplate)
│   ├── export/          CSV export (patients, bills)
│   ├── integration/     ADT + lab results JSON API
│   └── quality/         eCQM clinical quality measures
├── security/            JwtClaimMapper, LoginUser, DevJwtEncoder
```

## Response Envelope

All endpoints return `Result<T>`:

```json
{ "code": 200, "message": "ok", "data": { ... } }
```

Paginated endpoints return `Result<PageResult<T>>`:

```json
{ "code": 200, "message": "ok", "data": { "total": 100, "size": 10, "current": 1, "records": [...] } }
```

All responses are DTO/VO objects (never raw entities) — conversion lives in the DTO classes (`fromEntity()`).

---

## API Endpoints

### Auth — `/api/v1/auth`

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| POST | `/login` | public | Staff login — dev: BCrypt + local JWT, prod: Okta password grant |
| POST | `/refresh` | Bearer token | Refresh staff access token via IdP (not available in dev mode) |
| POST | `/logout` | Bearer token | Invalidate session at IdP / notify client to discard token |

### Patient Auth — `/api/v1/patient`

Patient accounts are self-managed (local `patient_auth` table, BCrypt + local JWT). No external IdP involvement.
Tokens are long-lived (default 24h, configurable via `app.security.patient-token-expiry-seconds`);
expired tokens require re-login.

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| POST | `/login` | public | Patient login — local BCrypt verification, returns locally-signed JWT + refresh token |
| POST | `/refresh` | public | Patient token refresh — validate refresh JWT (scp=refresh, role=PATIENT), returns new access+refresh token pair |

### User Management — `/api/v1/users`

All require `ADMIN` role.

Account status vocabulary — `0` disabled / `1` enabled, shared with `sys_role` and `sys_menu`, in `EnabledStatus` (Round 51.14). A disabled account is refused at login (**403 `Account is disabled`**) and its sessions are revoked (`force_logout_after`). Sending any other value is **400 `Unknown status: 7`**; omitting it means *enabled* on create and *unchanged* on update — an update that leaves the field out never re-enables a switched-off account.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10&keyword=` | Paginated user list |
| GET | `/{id}` | path | User detail (cached) |
| POST | `/` | body: SysUserFormDTO | Create user (`status` 1/0, absent = enabled) |
| PUT | `/{id}` | path + body | Update user (evicts cache; absent `status` keeps the current one) |
| PUT | `/{id}/unlock` | path | Unlock a locked account (clears failed attempts + lock expiry) |
| DELETE | `/{id}` | path | Soft-delete user (evicts cache) |
| GET | `/doctors` | — | Doctor list `DoctorOptionVO[]` `{id, username, realName}` (ADMIN,DOCTOR — used by appointment/prescription forms) |

### User Profile — `/api/v1/users/me`

Any authenticated user.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | @AuthenticationPrincipal | Current user profile |
| PUT | `/` | body: {realName, phone, email, gender} | Update profile |
| PUT | `/password` | body: {oldPassword, newPassword} | Change password |

### Role Management — `/api/v1/roles`

All require `ADMIN` role.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10&keyword=` | Paginated role list |
| POST | `/` | body: SysRoleFormDTO | Create role |
| PUT | `/{id}` | path + body | Update role |
| DELETE | `/{id}` | path | Soft-delete role |

### Menu Management — `/api/v1/menus`

All require `ADMIN` role.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/tree` | — | Menu tree (hierarchical) |
| GET | `/` | — | Flat menu list |
| POST | `/` | body: SysMenuFormDTO | Create menu |
| PUT | `/{id}` | path + body | Update menu |
| DELETE | `/{id}` | path | Soft-delete menu |

### Patient Management — `/api/v1/patients`

| Method | Path | Auth | Params | Description |
|--------|------|------|--------|-------------|
| GET | `/` | ADMIN,DOCTOR | `?page=1&size=10&keyword=` | Paginated patient list |
| GET | `/{id}` | ADMIN,DOCTOR | path | Patient detail (cached) |
| GET | `/{id}/case` | ADMIN,DOCTOR | path | FHIR R4 Bundle (Patient + Conditions + Encounters + Medications + Allergies) |
| POST | `/` | ADMIN,DOCTOR | body: PatientFormDTO | Create patient |
| PUT | `/{id}` | ADMIN,DOCTOR | path + body | Update patient (evicts cache) |
| GET | `/{patientId}/history` | ADMIN,DOCTOR | path | List medical history entries (append-only, ordered by date descending) |
| POST | `/{patientId}/history` | ADMIN,DOCTOR | body: {description} | Add medical history entry (recordedBy captured from auth) |
| GET | `/{patientId}/allergies` | ADMIN,DOCTOR | path | List allergy entries (append-only) |
| POST | `/{patientId}/allergies` | ADMIN,DOCTOR | body: {allergen, reaction?, severity?} | Add allergy entry |
| PUT | `/{patientId}/allergies/{id}/resolve` | ADMIN,DOCTOR | path | Resolve allergy entry (status → resolved, records resolvedBy + resolvedAt). Rejects if already resolved (409) |
| DELETE | `/{id}` | ADMIN | path | Soft-delete patient |

### Patient Portal — `/api/v1/patient/me`

All require `PATIENT` role.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | — | Current patient profile |
| PUT | `/` | body: `PatientSelfUpdateFormDTO` (12 fields) | Self-service profile update — full update, `@Size` bounded, 400 on an over-long field. Staff-verified fields are not part of the body at all — see the section below |
| GET | `/appointments` | `?page=1&size=10` | My appointments |
| PUT | `/appointments/{id}/cancel` | path | Cancel own appointment (status → 2). Rejects an appointment that is already cancelled/completed (409) and one whose time has passed (409) |
| GET | `/prescriptions` | `?page=1&size=10` | My prescriptions |
| GET | `/bills` | `?page=1&size=10` | My bills |
| GET | `/export` | — | HIPAA Right of Access — full data export (demographics + appointments + prescriptions + bills) |
| GET | `/observations` | `?loinc=&page=1&size=20` | My lab results — `PageResult<ObservationVO>`; `loinc` filters server-side |
| GET | `/observations/trend` | `?loinc=` (required) | Full history of one test (bounded single-test dataset) for trend rendering |
| GET | `/vitals` | — | My vital signs |
| GET | `/problems` | — | My problem list |
| GET | `/immunizations` | — | My immunizations |
| GET | `/care-plans` | — | My care plans |
| GET | `/referrals` | — | My referrals |
| GET | `/prior-auths` | — | My prior authorizations |
| GET | `/disclosures` | `?page=1&size=20` | HIPAA §164.528 accounting of disclosures — audit_log rows for my patientId |
| GET | `/consent` | — | My consent records |
| GET | `/refill-requests` | — | My prescription refill requests |
| POST | `/refill-requests` | body: {prescriptionId, reason?} | Request a refill for a prescription |
| GET | `/messages/conversations` | `?page=1&size=20` | My chat conversations (partner is matched on type **and** id, so a patient and a staff user sharing a number stay distinct) |
| GET | `/messages/{partnerId}` | `?page=1&size=50` | Chat messages with a staff member |
| POST | `/messages` | body: {receiverId, content} | Send a chat message to a staff account the patient may reach — see `POST /api/v1/messages` for the recipient rules and error codes (the patient needs an established conversation or a care relationship with that account) |
| PUT | `/bills/{id}/pay` | body: `PatientPayBillFormDTO` {paymentAmount (> 0, required), paymentMethod} | Pay own bill (PENDING → PAID). Ownership verified (403 for someone else's bill). DRAFT is not payable; a missing amount is 400, not 500 |
| PUT | `/password` | body: `PatientPasswordChangeFormDTO` {oldPassword, newPassword} | Change password — verifies the old one (400), enforces complexity (`@ValidPassword`) and the last-3 history policy |
| POST | `/patient/forgot-password` | body: {username} | Public. Issues a 30-min single-use reset token (logged to console in dev; identical response for unknown users — no enumeration) |
| POST | `/patient/reset-password` | body: {token, newPassword} | Public. Resets password (policy-enforced), clears lockout; token single-use, 401 on invalid/expired/reused |

### Appointments — `/api/v1/appointments`

| Method | Path | Auth | Params | Description |
|--------|------|------|--------|-------------|
| GET | `/` | ADMIN,DOCTOR | `?page=1&size=10&status=&patientId=` | Paginated list (DOCTOR scoped to own patients) |
| GET | `/conflicts` | ADMIN,DOCTOR | `?doctorId=&time=&excludeId=` | **Occupancy only** (R53-02): `[{ appointmentTime, durationMinutes }]` for slots overlapping the doctor's 30-min window (cancelled excluded; excludeId = self when editing). It used to return whole appointment records — patient name, chief complaint, notes — for any doctor's calendar, which bypassed the patient scope the detail endpoints enforce. Detailed conflicts remain available through `GET /appointments/{id}`, which is scoped |
| GET | `/{id}` | ADMIN,DOCTOR | path | Appointment detail |
| POST | `/` | ADMIN,DOCTOR | body: AppointmentFormDTO | Create (30-min conflict check) |
| PUT | `/{id}` | ADMIN,DOCTOR | path + body | Update (30-min conflict check) |
| DELETE | `/{id}` | ADMIN | path | Soft-delete |

Appointment statuses: 0 = Scheduled, 1 = Arrived, 2 = Cancelled, 3 = Completed, 4 = No-Show, 5 = Rescheduled, 6 = In Progress. Statuses 2/3/4 are terminal — update rejected with 409.

### Prescriptions — `/api/v1/prescriptions`

Prescription status vocabulary: `active` → `cancelled`, `completed`, or `generated` (the draft `/transmit` produces). All four are lower-case and live in `PrescriptionRxStatus` (Round 51.12). Only `active` is actionable — transmit, cancel and the patient-side refill request all refuse anything else with 409 — and `generated`/`completed`/`cancelled` are not deletable from the UI. `POST /` **rejects an unknown status with 400** (`Unknown prescription status: …`) instead of storing it as-is, which it used to do: a typo, or a value guessed from the UI's own dropdown, produced a row no guard could match. Case and surrounding space are forgiven and only the canonical value is stored (`"  Active "` → `active`).

| Method | Path | Auth | Params | Description |
|--------|------|------|--------|-------------|
| GET | `/` | ADMIN,DOCTOR | `?page=1&size=10&patientId=` | Paginated list (DOCTOR scoped to own patients) |
| GET | `/{id}` | ADMIN,DOCTOR | path | Prescription detail with items |
| GET | `/by-patient/{patientId}` | ADMIN,DOCTOR | path | All prescriptions for a patient (used by emergency break-glass) |
| POST | `/` | ADMIN,DOCTOR | body: PrescriptionFormDTO (+optional `overrideReason`) | Create + items. CDS (drug-drug, active-medication, allergy incl. cross-reactive) runs BEFORE save; severe/contraindicated warnings block (409) unless `overrideReason` is provided (persisted to cds_override). Prescriber identity (doctorId/NPI/DEA) is server-derived from the authenticated user |
| DELETE | `/{id}` | ADMIN | path | Soft-delete + items (button hidden in the UI for `generated`/`completed`/`cancelled`) |
| PUT | `/{id}/transmit` | ADMIN,DOCTOR | `?pharmacyId=` | Generate draft NCPDP XML for active prescriptions (non-controlled only). Returns `TransmitResultVO` `{status:"generated", format, messageId, xml}` — controlled substances are rejected (409, EPCS fail-closed) and nothing is ever marked "transmitted" (Review III C4) |
| PUT | `/{id}/cancel` | ADMIN,DOCTOR | path | Cancel prescription (active→cancelled). Rejects non-active (409). Prescriptions are cancel-reissue — no in-place edit endpoint (Round 28/34) |

### Prescription Refill Requests — `/api/v1/prescriptions/refill-requests`

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| GET | `/` | ADMIN,DOCTOR | Pending refill requests (patient → doctor approval workflow) |
| PUT | `/{id}/approve` | ADMIN,DOCTOR | Approve a refill request — consumes one refill from the prescription items (409 when none remain). POST create requires the prescription to belong to the patient, be active, and have no pending duplicate (Review III C8) |
| PUT | `/{id}/deny` | ADMIN,DOCTOR | body: {notes?} — deny a refill request |

### Billing — `/api/v1/bills`

Claim status vocabulary: `DRAFT` → `SUBMITTED` → `PENDING` → `PAID`, or `DENIED`. Only `PENDING` accepts a payment, and `PAID`/`DENIED` are terminal — both rules live in `BillClaimStatus` (Round 51.11). The `?claimStatus=` filter now **rejects an unknown value with 400** (`Unknown claim status: …`); it previously answered 200 with an empty list, which is indistinguishable from "no such bills".

| Method | Path | Auth | Params | Description |
|--------|------|------|--------|-------------|
| GET | `/` | ADMIN,DOCTOR | `?page=1&size=10&patientId=` | Paginated list (DOCTOR scoped to own patients) |
| GET | `/{id}` | ADMIN,DOCTOR | path | Bill detail |
| POST | `/` | ADMIN,DOCTOR | body: BillFormDTO | Create bill (DRAFT) |
| PUT | `/{id}/submit` | ADMIN,DOCTOR | path | Submit claim (DRAFT → SUBMITTED) |
| PUT | `/{id}/adjudicate` | ADMIN | body: {insurancePayment, adjustment, claimNumber, adjudicationDate} | Adjudicate (SUBMITTED/PENDING). Rejects PAID/DENIED (409) |
| PUT | `/{id}/pay` | ADMIN | body: {paymentAmount, paymentMethod} | Staff-side payment (PENDING → PAID). DRAFT not payable. Rejects PAID/DENIED (409) |
| PUT | `/{id}/deny` | ADMIN | body: {reason} | Deny claim (PENDING → DENIED). Rejects PAID (409) |
| DELETE | `/{id}` | ADMIN | path | Soft-delete |

Claim lifecycle: DRAFT → SUBMITTED → (adjudicate) → PENDING → (pay) PAID / (deny) DENIED.

### Charges (Superbill) — `/api/v1/charges`

Charge status vocabulary: `DRAFT` → `BILLED`, in `ChargeStatus` (Round 51.13). A charge is captured as `DRAFT` and becomes `BILLED` when it is converted; only `DRAFT` can be converted (`409 Charge is not in DRAFT status`). No endpoint accepts a status from the client — the create path always writes DRAFT — so there is no unknown-value case to reject here.

Requires `ADMIN` or `DOCTOR`. Charge capture linked to appointments, convertible to bills.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10&patientId=` | Paginated charge list (`ChargeVO`; DOCTOR scoped to own patients) |
| POST | `/` | body: {patientId*, chargeAmount*, appointmentId?, cptCodes?, icd10Codes?, units?, visitType?, notes?} | Create charge (DRAFT). `patientId` and `chargeAmount` required (400 otherwise; amount must be ≥ 0) |
| PUT | `/{id}/convert` | path | Convert DRAFT charge → bill (`BillVO`; status → BILLED, creates Bill, copies `appointmentId` onto it). Non-DRAFT → 409; an appointment that **already has any bill** → 409 `Appointment 201 is already billed (bill 500)` — a visit is billed once (Round 51.1) |

### Referrals — `/api/v1/referrals`

Requires `ADMIN` or `DOCTOR`. Referral lifecycle: PENDING → SCHEDULED → COMPLETED → CLOSED (status transitions via update).

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10&patientId=` | Paginated referral list |
| GET | `/patients/{patientId}/referrals` | path | All referrals for a patient |
| POST | `/` | body: ReferralForm | Create referral. `referringDoctorId` optional — defaults to the authenticated doctor |
| PUT | `/{id}` | path + body | Update status/appointmentDate/completionDate/notes (Schedule/Complete/Close) |

### Problems (Problem List) — `/api/v1/patients/{patientId}/problems`

Requires `ADMIN` or `DOCTOR`. SNOMED CT + ICD-10 coded problem list. Status: ACTIVE / RESOLVED.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10` | Paginated problems for a patient |
| POST | `/` | body: {snomedCode?, snomedDisplay, icd10Code?, onsetDate?, severity?, notes?} | Add problem (default status ACTIVE) |
| PUT | `/{id}` | path + body | Resolve (`status=RESOLVED` + resolutionDate) or update severity/notes |

### Vital Signs — `/api/v1/patients/{patientId}/vitals`

Requires `ADMIN` or `DOCTOR`. BP/HR/temp/RR/O₂/BMI.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10` | Paginated vital signs for a patient |
| POST | `/` | body: {systolicBp?, diastolicBp?, heartRate?, temperature?, respiratoryRate?, oxygenSaturation?, heightCm?, weightKg?, bmi?, notes?} | Record vital signs |

### Immunizations — `/api/v1/patients/{patientId}/immunizations`

Requires `ADMIN` or `DOCTOR`. CVX-coded immunizations.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10` | Paginated immunizations for a patient |
| POST | `/` | body: {vaccineName, cvxCode?, administrationDate?, lotNumber?, manufacturer?, doseNumber?, site?, route?, notes?} | Record immunization (default status `completed`) |

### Care Plans — `/api/v1/patients/{patientId}/care-plans`

Requires `ADMIN` or `DOCTOR`. Status: ACTIVE / COMPLETED.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10` | Paginated care plans for a patient |
| POST | `/` | body: {title, goal?, interventions?, startDate?, targetDate?, notes?} | Create care plan (default status ACTIVE) |
| PUT | `/{id}` | path + body | Update status/completedDate/notes |

### Prior Authorizations — `/api/v1/prior-auths`

Requires `ADMIN` or `DOCTOR`. Status: PENDING → APPROVED / DENIED.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=10&patientId=` | Paginated prior auth list |
| POST | `/` | body: {patientId, authType, itemName?, itemCode?, insurancePayer?, notes?} | Create prior auth (default status PENDING) |
| PUT | `/{id}` | path + body | Approve (`status=APPROVED` + authNumber + resolvedAt) or deny (`status=DENIED` + resolvedAt) |

### Formulary — `/api/v1/formulary`

Requires `ADMIN` or `DOCTOR`. Drug formulary lookup. (`GET /formulary/check` was removed in Round 51.10 — no caller in the UI, no test, and its only repository method went with it. The path is now matched by `/{rxnormCode}`, so a stale caller gets `200 {"data":[]}` rather than a 404.)

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/{rxnormCode}` | path | All formulary entries for a drug across payers |

### Chat (Staff) — `/api/v1/messages`

Requires `ADMIN` or `DOCTOR`. Message parties are typed (`STAFF` = sys_user id, `PATIENT` = patient id) because the two ID spaces overlap (Round 44 fix R2-1).

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/conversations` | `?page=1&size=20` | Paginated conversation list — each record carries `partnerType` (`STAFF`/`PATIENT`). Ordering is `lastMessageTime` DESC then conversation id DESC, and `total` is the number of threads (Round 54.2) |
| GET | `/safety-notice` | — | The fixed, versioned emergency/help notice shown in the chat (Round 54.4): `{version, emergencyNotice, responseNotice}`. Deterministic — no model, retriever or external service is consulted. A client must keep showing a fixed emergency notice if this call fails, so the notice is never absent while the composer works |
| GET | `/unread-count` | — | Total unread message count (sidebar badge) |
| GET | `/{partnerId}` | `?partnerType=STAFF\|PATIENT&page=1&size=50` | Paginated messages with partner (auto-read). `partnerType` required, invalid value → 400 |
| POST | `/` | body: {receiverId, receiverType, content, clientMessageId?} | Send a message. `receiverType` required (`STAFF`/`PATIENT`), missing/invalid → 400. `clientMessageId` (≤100 chars) makes the send idempotent for that sender (Round 54.3) |

`MessageVO` carries `senderType`/`receiverType` and the `clientMessageId` it was stored under (null when the client sent none); `ConversationVO` carries `partnerType`.

**Notifications are after-commit hints (Round 54.4).** A stored message publishes `new_message` to the receiver's SSE stream only once its transaction has committed, so a rolled-back send never notifies; a notification that fails is logged and does not undo (or report as failed) the message that is already stored. Reconnecting clients reconcile from the database — the stream is a refresh hint, not the delivery record. Durable dispatch and reconciliation arrive with Round 55.2.

**Idempotent sends (Round 54.3).** A `clientMessageId` is scoped to the sender's typed identity — a staff account and a patient may reuse the same string, and two staff accounts never collide. Repeating a send with the same key **and the same payload** (receiver type, receiver id, content) returns the message that already exists with `200`, without a second row, thread increment or `new_message` event; the same key with a **different payload** is `409`. Without a key every send is stored, which is the pre-54.3 behaviour. Concurrent repeats of one key resolve to a single message.

**Sender and recipient rules (Round 54.1).** The sender is the Bearer token's identity — no request field can name it, so a staff token cannot send as a patient or as another staff member. `ChatService` validates the pair before anything is persisted; a rejected send writes no `message` row and publishes no `new_message` event.

| Pair | Accepted when | Rejection |
|------|---------------|-----------|
| STAFF → PATIENT | the patient record exists (not soft-deleted) **and** its portal account exists, is not deleted and is enabled **and** either the two already have a conversation **or** the sender has clinical access to the patient (`DOCTOR` scoped by appointment/prescription, `ADMIN` unscoped, or a valid emergency token for that patient) | `404` patient not found, `404` portal account not found/disabled/deleted, `403` no care relationship and no existing conversation |
| STAFF → STAFF | the receiver exists and is enabled | `404` not found or disabled |
| PATIENT → STAFF | the receiver exists and is enabled **and** either the two already have a conversation **or** the patient has a care relationship with that account (appointment or prescription) | `404` not found or disabled, `403` no care relationship and no existing conversation |
| PATIENT → PATIENT | never | `403` (not reachable through the portal controller, which pins `receiverType` to `STAFF`; enforced at the service boundary) |
| any → self, unknown `receiverType`, missing `receiverId` | never | `400` |

**An existing conversation authorizes both directions, identically.** A thread whose appointment or prescription has since ended stays two-way: the same relationship rule (care relationship **or** established conversation) is applied whether the staff member or the patient is sending, so one side can never be able to reply where the other cannot.

**Messaging permission is not record permission.** The clinical scope is only *read* by the messaging check (`DoctorPatientScope.permits`) as one accepted reason to reach a patient; an existing conversation is never added to that scope. A doctor who may reply in a thread with a patient they are no longer related to still gets `403` on that patient's clinical, billing, export and FHIR reads.

**A locked-out portal account is still a deliverable mailbox.** Lockout (`locked_until`) is a temporary login state, not a disabled account, so it does not block delivery; only a missing, soft-deleted or status-disabled portal account does.

A staff identity that cannot be verified (no authentication, an unexpected principal, or a principal with no `ADMIN`/`DOCTOR` role) can never resolve the patient scope to "unfiltered": `DoctorPatientScope` answers `401`/`403` instead, and the same rule backs every scoped clinical/billing/export/FHIR read.

**Conversations are stored rows (Round 54.2).** A thread is a `chat_conversation` record holding the canonical typed pair (`partyAType/partyAId` sorted before `partyBType/partyBId`), its last message and time, a message count and a revision that increments per message. Listing is therefore a database query with real paging: a busy thread can no longer push a quieter one out of the list, and `page=2` means the second page of threads rather than the second page of a 20-message window. Sending a message updates the thread in the same transaction (a create-or-update, so two senders — including two first messages on a new thread — cannot lose each other's message or revision); history that predates the table — and a database upgraded from the previous schema — is filled in by a startup backfill that only inserts threads it cannot find. The last-message pointer only moves forward, ordered by message time then message id at whole-second precision (what MySQL's `TIMESTAMP` keeps) — the same clock the message row itself is written with, so a stored message and its thread cannot disagree about when it was sent. A message created earlier but recorded later cannot rewind a preview or reorder the list, and two threads active within the same second are ordered by conversation id. The request and response shapes did not change.

### Chat SSE Ticket — `POST /api/v1/chat/sse-ticket`

Requires `ADMIN`/`DOCTOR`/`PATIENT` (Bearer JWT via header). Returns `{ "ticket": "<random>", "expiresIn": 30 }` — a single-use, 30-second ticket bound to the caller's `(type, userId)`. The JWT never appears in a URL.

### Chat SSE — `GET /api/v1/chat/subscribe?ticket=<ticket>`

Server-Sent Events endpoint for real-time message push. `permitAll` in the security chain — authentication is the single-use ticket obtained from `POST /api/v1/chat/sse-ticket` (EventSource cannot send Authorization headers). Invalid/expired/reused ticket → 401. Returns `text/event-stream` with `new_message` events. Emitters are keyed `type:id` so a patient and a staff user with the same numeric id cannot overwrite each other's connection.

### Chat (Patient) — `/api/v1/patient/me/messages`

Requires `PATIENT`. Same endpoints as staff chat (including `GET /unread-count` and `GET /safety-notice` — the same fixed, versioned notice, served without any model involvement), except: `GET /{partnerId}` and `POST /` need no `partnerType`/`receiverType` — partners are always `STAFF` (patients only chat with staff).

### Dashboard — `/api/v1/dashboard`

Requires `ADMIN` or `DOCTOR`.

| Method | Path | Description |
|--------|------|-------------|
| GET | `/stats` | Aggregate stats (cached 30 min): `totalPatients`, `todayAppointments`, `scheduledAppointments`, `monthlyRevenue`, `monthlyPrescriptions`, `pendingBills`, `appointmentStatusDistribution`, `revenueTrend` |

**The counters follow the same doctor scoping as the lists** — a `DOCTOR`'s `totalPatients` is the size of `/api/v1/patients` for that same token, `pendingBills` matches `/api/v1/bills?claimStatus=PENDING`, `scheduledAppointments` matches `/api/v1/appointments?status=0`; `ADMIN` sees the whole practice. These are raw `JdbcTemplate` queries, so unlike the JPA-backed lists they do **not** inherit `@SQLRestriction` or scoping automatically — both are applied by hand in `DashboardService`, and `DashboardIntegrationTest` asserts the agreement for both roles (before Round 51.7 a doctor was told "Total Patients 4" while their own list held 2).

### Export — `/api/v1/export`

Requires `ADMIN` or `DOCTOR`. DOCTOR role is scoped to own patients only (from appointments/prescriptions); ADMIN exports all records. The scope is applied in the query, so a scoped file contains exactly the rows the same caller can list (Round 51.9); an empty scope yields a header-only file.

| Method | Path | Description |
|--------|------|-------------|
| GET | `/patients` | CSV download (DOCTOR: own patients; ADMIN: all). PHI masked: phone→last4, email→j***@domain |
| GET | `/bills` | CSV download (DOCTOR: own patients' bills; ADMIN: all). Claim numbers masked |

### Audit Logs — `/api/v1/audit-logs`

Requires `ADMIN`. HIPAA §164.312(b) compliance.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?page=1&size=20&userId=&patientId=&module=&action=&fromDate=&toDate=` | Search/filter audit logs |
| GET | `/distinct-values` | — | Distinct module/action values for filter dropdowns |
| GET | `/verify` | — | Tamper-evidence check: verifies every row_hash and the prev_hash chain, returns `IntegrityReportVO` `{intact, brokenRowId, breakReason}` where `breakReason` is `ROW_HASH` (the row's fields no longer hash to its stored digest — rewrite) or `CHAIN` (the row hashes correctly but points at a different predecessor — a forked append, not tampering); `brokenRowId` is `-1` and `breakReason` null when intact (Review III M2, R53-08) |

### FHIR — `/api/v1/fhir`

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| GET | `/metadata` | public | CapabilityStatement (FHIR 4.0.1 + SMART on FHIR security) |
| GET | `/Patient/{id}` | ADMIN,DOCTOR | FHIR Patient resource (SSN masked to last-4); DOCTOR limited to own patient scope (403 otherwise, emergency token exempt) |
| GET | `/Patient` | ADMIN,DOCTOR | FHIR search (`?_id=100`) returning Bundle; DOCTOR: `_id` outside scope → 403, no `_id` → results filtered to scope |
| GET | `/Observation/{id}` | ADMIN,DOCTOR | FHIR Observation resource; DOCTOR limited to own patient scope |
| GET | `/Observation` | ADMIN,DOCTOR | FHIR search `?patient=&code=&_count=` returning Bundle (default 100, capped at 500) |

Observation `effectiveDateTime` is serialised as one well-formed FHIR dateTime at the precision the row has — seconds always (minute-only input becomes `…T08:00:00`), milliseconds when present (`…T08:00:30.500`) — and carries **no offset**: `observation.effective_date` is stored as wall-clock time, so emitting `Z` or an offset would assert a time zone the data never had. Both the detail and the search response go through the same builder, so they cannot drift (R53-09).

### Consent — `/api/v1/consent`

Requires `ADMIN` or `DOCTOR`.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?patientId=` | List consent records for a patient |
| POST | `/` | body: {patientId, consentType, scope} | Create consent record |
| PUT | `/{id}/revoke` | path | Revoke a consent |

### Emergency Access — `/api/v1/emergency`

Requires `ADMIN` or `DOCTOR`. Break-glass access with mandatory audit.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| POST | `/access/{patientId}` | body: {reason} | Returns `EmergencyAccessTokenVO` {token, expiresInMinutes, patientId} — short-lived (30min) JWT with `scope=EMERGENCY` + `patientId` claim. Use this token to access the specific patient's data via `/patients/{id}` |
| GET | `/history` | `?patientId=&audited=0` | View emergency access history — `EmergencyAccessVO[]` (filter by patient or unreviewed; ADMIN only) |
| PUT | `/{id}/review` | path | Mark emergency access as reviewed — sets `audited=1`, `reviewedBy`, `reviewedAt` (ADMIN only) |

### Key Management — `/api/v1/admin/keys`

Requires `ADMIN`.

| Method | Path | Description |
|--------|------|-------------|
| GET | `/history` | Key lifecycle audit trail (KEY_INIT / KEY_ROTATION events) |
| POST | `/rotate` | Trigger runtime key rotation — body: {newKey, oldKey}. Records the new key fingerprint in key_audit; **must** be followed by updating AES_KEY (new) and AES_KEY_PREVIOUS (old) in env before restart (Review III C2) |
| GET | `/rotation-status` | Key rotation migration progress — `remainingByTable` is the **rows still on the previous key** per column, counted by a read-only verification pass after the scan (R53-03). It used to report rows migrated, then force the value to zero, so a completed-looking entry could hide a skipped batch |

### CDS — `/api/v1/cds`

Requires `ADMIN` or `DOCTOR`. Clinical Decision Support — pre-prescription screening.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| POST | `/check` | body: {patientId, items[{rxnormCode, drugName}]} | Check drug-drug interactions + drug-allergy contraindications before prescribing. Returns `{passed, warnings[]}` |
| GET | `/drugs` | `?rxnorm=` | Drug name lookup by RxNorm code (unknown code → empty drugName) |

### Integration — `/api/v1/integration`

Requires `ADMIN` or `DOCTOR`. Mirth Connect JSON integration for ADT and lab results.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| POST | `/adt` | body: AdtEventDTO, header `X-Integration-Key` | ADT event (A01/A03/A08) — upsert Patient by MRN. Returns `IntegrationAckVO` `{status:"ACK", sourceMessageId}` |
| POST | `/lab-results` | body: LabResultDTO, header `X-Integration-Key` | Returns `IntegrationAckVO` `{status, sourceMessageId, recordsCreated}`. Batch lab results with sourceMessageId dedup. `results[].abnormalFlag` accepts the HL7 set and is **normalised to one character** before storage (`HH/HU → H`, `LL/LU → L`, `N`, `A`; anything else → null) because the column is `CHAR(1)` (Round 51.4) |

### Lab Results — `/api/v1/patients/{id}/observations` + `/api/v1/loinc`

Requires `ADMIN` or `DOCTOR` (catalog also `PATIENT`). Lab trend analysis and LOINC catalog.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/patients/{id}/observations` | `?loinc=&page=1&size=20` | Paginated lab results (`PageResult<ObservationVO>`); `loinc` filters server-side |
| GET | `/patients/{id}/observations/trend` | `?loinc=` (required) | Full history of one test for trend rendering |
| GET | `/loinc/catalog` | — | Full LOINC dictionary (ADMIN,DOCTOR,PATIENT) |
| GET | `/loinc/panel/{parentCode}` | path | LOINC codes grouped by panel (CBC/BMP/LIPID) |

### FHIR Observation — `/api/v1/fhir/Observation`

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| GET | `/Observation/{id}` | ADMIN,DOCTOR | Single FHIR Observation resource; DOCTOR limited to own patient scope (403 otherwise) |
| GET | `/Observation?patient=` | ADMIN,DOCTOR | Observations by patient (Bundle); DOCTOR: patient outside scope → 403; no `patient` param → results filtered to scope |

### Pharmacy — `/api/v1/pharmacies`

Requires `ADMIN` or `DOCTOR`.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/` | `?zip=&state=` | Search pharmacy directory |

### ePrescribing — `/api/v1/prescriptions/{id}/transmit`

Requires `ADMIN` or `DOCTOR`.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| PUT | `/{id}/transmit` | `?pharmacyId=` | Transmit prescription via NCPDP SCRIPT, EPCS audit if controlled substance. Returns `TransmitResultVO` `{status, format, messageId, xml}` |

### eCQM — `/api/v1/quality`

Requires `ADMIN` or `DOCTOR`. CMS MIPS/MACRA clinical quality measures.

| Method | Path | Params | Description |
|--------|------|--------|-------------|
| GET | `/measures` | — | List all quality measure definitions |
| GET | `/measures/{cmsId}/report` | path | Latest persisted performance report (CMS122/CMS125/CMS165) — `QualityReportVO` (10 keys) |
| POST | `/measures/{cmsId}/calculate` | path | Run the measure calculation now; result persisted to `quality_result`. Same `QualityReportVO` shape as the read-back — **`title` is the measure's own title in both** (it used to be the target description here, so one key meant two different things); the description lives in `performanceTarget` |
| GET | `/measures/{cmsId}/history` | path | Persisted calculation history for a measure |

---

## Security

### OAuth2 Flow
1. Client authenticates against external IdP (Okta / Auth0) and receives a JWT access token.
2. Client sends `Authorization: Bearer <token>` on all requests.
3. `OAuth2ResourceServer` config validates the JWT against the IdP's JWKS endpoint.
4. Custom `JwtAuthenticationConverter` maps IdP claims (roles, permissions, sub) to Spring Security `GrantedAuthority` and builds a `LoginUser` principal.
5. `@PreAuthorize("hasRole('ADMIN')")` / `hasAnyRole(...)` enforces access on controller methods.

### Role-Based Access

| Role | Scope |
|------|-------|
| ADMIN | Full access — all endpoints |
| DOCTOR | Patient/appointment/prescription/bill CRUD, dashboard, export, chat, own profile. **Clinical/billing data is scoped to own patients** (patients they have appointments or prescriptions with) — see note below. |
| PATIENT | Patient portal (`/api/v1/patient/me/*`), patient chat (`/api/v1/patient/me/messages/*`) |

### DOCTOR Patient Scoping (Round 47)

For `DOCTOR`, clinical/billing data endpoints are scoped to the doctor's own patients (defined as patients where the doctor has appointments or prescriptions — `DoctorPatientScope` in `common/security`, fed by a `DoctorPatientScopeProvider` per module so that the shared kernel never imports a module):

- **List endpoints** (`appointments`, `prescriptions`, `charges`, `referrals`, `prior-auths`, refill pending list) filter rows to in-scope patients; ADMIN sees all.
- **By-patient read/update endpoints** (vitals, observations + trend, problems, care-plans, immunizations, patient history/allergies, FHIR case, referral/prior-auth lists, appointment/prescription/bill detail, charge convert, refill approve/deny) return **403** for out-of-scope patients.
- **Create endpoints** (vitals, problems, care-plans, immunizations, patient history/allergies, referrals, prior-auths) return **403** when the target patient is out of scope.
- **The patient directory** (`GET /patients`, `GET /patients/{id}`, patient search dropdowns, patient creation) stays open — booking or prescribing for a new patient establishes the care relationship.
- **Emergency break-glass tokens** (`scope=EMERGENCY`, `patientId` claim) bypass the scope for the named patient.
- **Only a verified staff identity is unscoped or scoped at all** (Round 54.1): `ADMIN` resolves to "no filter", `DOCTOR` to its own patient set. A missing `Authentication`, a principal this application did not issue, or a principal without `ADMIN`/`DOCTOR` now fails closed — `401` and `403` respectively — instead of reading as `ADMIN`. A patient identity is refused rather than resolved through the doctor providers, which used to hand patient *N* the patient list of doctor *N*.

### Data Encryption
- **Passwords**: BCrypt hashed + complexity policy (8+ chars, upper/lower/digit/special) + history enforcement (last 3 cannot be reused). The complexity rule applies to a password that is **supplied**: where the field is optional (`PUT /api/v1/users/{id}`), an absent or blank value keeps the current password rather than failing validation (M8.5) — required fields carry `@NotBlank` of their own
- **PHI fields**: AES-256-GCM via `@Convert(converter = AesAttributeConverter.class)`, versioned key format supporting rotation (`app.aes.key` / `app.aes.key.previous`)
- **Redis cache safety**: `PhiMaskingRedisSerializer` automatically redacts `@PhiField`-annotated DTO fields to `[PHI-REDACTED]`
- **Token validation**: External IdP JWKS; no local secret management needed

### Account Security
- System users: 5 failed logins → 15-minute lockout (matching patient lockout)
- Patients: 5 failed logins → 15-minute lockout
- Token expiry: configurable via `app.security.access-token-expiry-seconds` (default 7200s)
- Security headers: HSTS (1yr), X-Content-Type-Options, X-Frame-Options DENY, XSS Protection, Cache-Control

### Data Retention
- Audit logs: nightly **archival** (flag flip, not a delete) of rows older than `app.retention.audit-log-days` (default 2190 = 6 years), by `common/job/DataRetentionJob` at `app.retention.cron`
- Soft-deleted records: **no purge runs.** An earlier version of this document described a `app.retention.soft-delete-days` policy; the knob existed in `application.yml`, nothing read it, and it has been removed (M8.5). Physically removing a patient's soft-deleted clinical rows on a timer is a compliance decision, not a clean-up task, so it is left unimplemented rather than half-configured

## Infrastructure

### Cache (Redis)

| Cache | Key | TTL | Eviction |
|-------|-----|-----|----------|
| `patients` | `#id` | 30 min | on create → all; on update/delete → by id |
| `users` | `#id` | 30 min | same pattern |
| `dashboard` | `stats:<scope>` — `ALL` for ADMIN, the sorted patient-id list for a DOCTOR | 30 min | none |

> The dashboard key must carry the scope: it used to be the constant `'stats'`, which is harmless while `spring.cache.type: none` (the h2 profile) but under Redis handed the first caller's numbers to everyone else (Round 51.7).

### Audit Logging
AOP-based via `@Auditable(module, action)`. Captures userId, username, module, action, targetId, patientId, IP, timestamp → `audit_log` table. Applied to all CUD service operations, and to **reads that target a single patient**: opening a patient (`patient:VIEW`), their history/allergies (`VIEW_HISTORY`/`VIEW_ALLERGIES`), vitals/problems/immunizations/care-plans/referrals/consent/observations/prescriptions (`VIEW`), the FHIR patient and observation reads (`FHIR_VIEW`) and the FHIR case bundle. The row carries the `patientId`, so the portal's own access history (`GET /api/v1/patient/me/disclosures`) can show who opened the record. Unaudited by design: list/search endpoints with no single patient (patient search, FHIR search) and reference data (LOINC catalog). **21 CFR Part 11 compliant:** SHA-256 `row_hash` for tamper detection, soft-delete (`archived` flag) instead of physical deletion, login success/failure audited with reason codes.

### Patient self-service update — `PUT /api/v1/patient/me`

Body: `PatientSelfUpdateFormDTO` — exactly the twelve fields a patient may change:
`phoneMobile`, `phoneHome`, `phoneWork`, `email`, `addressLine1`, `addressLine2`,
`city`, `state`, `zipCode`, `emergencyContactName`, `emergencyContactPhone`,
`emergencyContactRelation`. Each carries a `@Size` bound derived from its encrypted
column (`VARCHAR(200)` fits 71 characters of plaintext, `VARCHAR(300)` fits 121;
`emergencyContactRelation` is not encrypted and is bounded by its `VARCHAR(50)`);
an over-long value returns **400** naming the field instead of a database error.

**Behaviour changes (M8.2):** the body used to be an untyped `Map`, and
staff-verified fields sent alongside it were silently ignored. They are now simply
not part of the contract — legal name, MRN, date of birth, sex at birth, insurance
and allergies cannot be changed from this endpoint at all (an unknown key is
ignored, so sending `name` changes nothing). The endpoint is also a true **full
update**: a field omitted from the body is cleared, where previously only the keys
present were touched. The portal submits all twelve.

### Error status contract

`Result<T>` carries the same code as the HTTP status. The mapping is deliberate, not incidental:

| Situation | Status |
|-----------|--------|
| Business rule rejected (`BusinessException`), bean validation, malformed JSON, a non-numeric path variable, a missing parameter | **400** |
| Not authenticated / token rejected | **401** (empty body, `WWW-Authenticate: Bearer`) |
| Authenticated but not permitted (`@PreAuthorize`) | **403** |
| Unknown path | **404** `No such endpoint` |
| Verb not allowed on a known path | **405** `Method not allowed` |
| Anything else | **500**, logged with a stack trace |

An unrecognised path or verb used to answer 500 because the catch-all handler swallowed Spring's `NoResourceFoundException`/`HttpRequestMethodNotSupportedException` — clients saw a server error for their own mistake (fixed in M6).

**The 403 row above was aspirational until M8.4.** `SecurityConfig` guards the URL tree with `authenticated()` only, so every role check in this application is a `@PreAuthorize` on a controller method — and its `AuthorizationDeniedException` was thrown *inside* the DispatcherServlet, where the catch-all turned it into `500 Internal server error` plus an ERROR stack trace. Measured before the fix: a patient token on `/api/v1/patients`, a doctor token on the ADMIN-only `/api/v1/audit-logs`, and a staff token on `/api/v1/patient/me` all answered 500. A dedicated handler now maps it to `403 Access denied` (body identical to a `BusinessException(FORBIDDEN)`, so the frontend cannot tell the two apart — which is the point).

### Pagination (all list endpoints)

`?page` is 1-based; `?size` is capped at **200** (`common/base/Pages.java`, also referenced by `PageQuery`). Out-of-range values are **rejected with 400**, never clamped — a client asking for 10 000 rows is told no rather than silently given 200. Two message shapes exist because two mechanisms enforce the same limit: raw `@RequestParam` endpoints answer `{"code":400,"message":"Size must be between 1 and 200"}`, `PageQuery`-bound endpoints answer `size: Size must be at most 200` (bean validation). FHIR endpoints use their own `_count` cap of 500, per the FHIR contract.

**Behaviour change (M7):** before this round the raw-parameter endpoints had no bound at all and `?size=9999` was served; the frontend used exactly that for CSV export and `size: 999` for a patient dropdown.

### Internal agent endpoints (service-to-service, Round 55.3)
The agent service authenticates with **two** credentials that mean different things, and
neither is a patient JWT. `X-Agent-Service-Token` names the calling process — it must equal
`app.agent.inbound-token` (`AGENT_INBOUND_TOKEN`), and a blank value denies every call. Java's
own calls out carry `Authorization: Bearer <app.agent.outbound-token>` (`AGENT_OUTBOUND_TOKEN`):
the two values are deliberately different, so a credential leaked in one direction cannot be
replayed in the other. `X-Agent-Capability` is an opaque, short-lived token bound to one run
and one execution generation; the server stores only its SHA-256 digest.

| Endpoint | What it returns / does |
|---|---|
| `GET /api/v1/internal/agent/runs/{runId}` | The run context a worker may see: `runId`, `patientId`, `conversationRevision`, `state`, `generation` |
| `POST /api/v1/internal/agent/runs/{runId}/results` | A result for the generation the worker was given (`{generation, outcome}`); the run moves to `WAITING_REVIEW` and the capability is revoked |

These two operations are the whole internal allowlist. Every call checks the service token,
the capability's run and generation, the capability's expiry, the run state (`RUNNING`), the
run's **live lease and deadline** and the patient's current account state; a stale generation
(a re-dispatch), a completed run, or an expired lease is refused even before the reconcile
sweep notices. The result write repeats the lease and deadline checks inside its own UPDATE,
so nothing can slip in between the check and the write. Passing the service token to a
patient-facing endpoint buys nothing — those still require a JWT, so such a request is 401.

`POST .../results` carries a **provisional** payload: Round 57 replaces `outcome` with the
draft/review contract. Since Round 56.1 the outcome string carries the routing decision
(`<INTENT>:<RISK>:DRAFT_READY`, e.g. `APPOINTMENT:ROUTINE:DRAFT_READY`). The authorization checks
around it are final.

### Agent service endpoint (Java → Python, internal)
`POST /internal/v1/runs` on the service. `Authorization: Bearer <AGENT_OUTBOUND_TOKEN>` (Java's
outbound token, i.e. the service's `MEDICAL_AGENT_INBOUND_TOKEN`); a missing or wrong value is
401. `X-Agent-Capability` is required (400 when absent) and is the per-attempt capability from
Java. The body is `run-start.request.schema.json`, which since Round 55.4 includes
`execution_generation` — the worker echoes it when it submits a result, so Java can refuse a
stale attempt.

The endpoint answers 202 `{"run_id":…, "status":"ACCEPTED"}` only after the graph has run and
the result has been submitted to `POST /api/v1/internal/agent/runs/{runId}/results` (with the
service's outbound token and the same capability). A malformed body is 422 before any model
work.

### Staff review queue (Round 57.1)
`GET /api/v1/agent/reviews` (ADMIN, DOCTOR) returns one item per thread where the patient spoke
last: `messageId`, `patientId`, `runId`, `state`, `intent`, `risk`, `requiresClinician`, `draft`,
`citations`, `validation`, `claimedBy`, `claimedByMe`, and — for a human-only item — `reason`
(`NO_RUN` / `RUN_FAILED` / `RUN_PENDING` / `NO_RESULT`) with `draft: null`.

`POST /api/v1/agent/reviews/{runId}/claim` takes the run for review: 200 for the claimant (repeat
claims are idempotent), **409** when another reviewer holds it, **403** when the patient is outside
the caller's scope. Both endpoints refuse a patient token with **403**.

The result the worker submits at `POST /api/v1/internal/agent/runs/{runId}/results` is now the v1
result contract: `contract_version`, `run_id`, `generation`, `intent`, `risk`, `requires_clinician`,
`draft`, `citations[]` and `validation{ok,kind,reasons,rejected_reasons}` — see
`contracts/agent/v1/run-result.request.schema.json`.

### Review decisions (Round 57.2)
`POST /api/v1/agent/reviews/{runId}/approve` (ADMIN, DOCTOR) with `{"finalText": "..."}` (optional)
publishes the reply in one transaction: **200** with `{runId, decision, actorId, publishedMessageId,
finalText, edited, noticeAppended}`; **409** when the run is not `WAITING_REVIEW` (including a lost
concurrent approval); **403** outside the caller's scope or for a patient token.

`POST /api/v1/agent/reviews/{runId}/reject` with `{"reason": "..."}` (required) marks the draft
refused and publishes nothing; the patient's message stays in the queue as a human-only item with
`reason: REJECTED`.

### Review audit trail (Round 60.1)
`GET /api/v1/agent/reviews/{runId}/events` (ADMIN, DOCTOR) returns the latest 200
`agent_review_event` entries in chronological order (`id`, `runId`, `action`, `actorType`,
`actorId`, `detail`, `createTime`) for that run: **200** with `[]` when no events exist yet;
**404** when the run does not exist; **403** when the run's patient is outside the caller's scope
or for a patient token. Read-only `GET /events` denials do not append rows to
`agent_review_event` (only mutating `claim` / `approve` / `reject` authorization denials and
`approve` / `reject` decision refusals are logged, carrying `actorType`: `STAFF`, `PATIENT`, or
`UNKNOWN`).

### Agent appointment reads (Round 58.1)
`GET /api/v1/internal/agent/runs/{runId}/appointments?limit=10` and
`GET /api/v1/internal/agent/runs/{runId}/appointments/{appointmentId}` (service token + capability).
The patient is the run's patient; a request cannot name another one. Response items carry
`appointmentId`, `status`, `startTime`, `timezone`, `durationMinutes`, `providerName`, `department` —
no chief complaint, notes, description or codes. Upcoming is future-only, excludes cancelled,
completed and no-show appointments, is capped at 20 items and 365 days, and another patient's
appointment is **404**. Stored times are server-local wall times: `startTime` keeps those digits and
`timezone` is the server's zone (`ZoneId.systemDefault()`), so the label never disagrees with the
value. There is no separately configurable appointment zone.

### Rate Limiting
Redisson `RRateLimiter` filter: 10 req/min/IP on login, 20 req/min/IP on token refresh, 5 req/hour/IP on CSV export. Returns HTTP 429.

### Encryption
AES-256-GCM via JPA `@Convert` — transparent at-rest encryption. PBKDF2-HMAC-SHA256 (310k iterations) key derivation. Versioned ciphertext for key rotation. Redis cache PHI automatically redacted by `PhiMaskingRedisSerializer` + `@PhiField`.

### Database Conventions
- All entities extend `BaseEntity`: `id` (auto-generated), `createTime`, `updateTime` (auto-managed via `@PrePersist`/`@PreUpdate`), `isDeleted` (logical delete via `@SQLDelete`)
- `@Version` optimistic locking on critical entities
- No physical deletes — `@SQLDelete(sql = "UPDATE {table} SET is_deleted = 1 WHERE id = ? AND version = ?")`
- `@SQLRestriction("is_deleted = 0")` on entity level for automatic soft-delete filtering (Hibernate 6.x)

### FHIR Interoperability
- HAPI FHIR R4 provides standard US healthcare data models.
- `GET /api/v1/patients/{id}/case` returns a FHIR Bundle containing Patient, Condition, AllergyIntolerance, Encounter, and MedicationRequest resources.
- All FHIR resources use standard coding systems (SNOMED CT, LOINC, RxNorm) where applicable.
