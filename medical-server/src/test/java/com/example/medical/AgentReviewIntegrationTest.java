package com.example.medical;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Round 57.2 — approve, edit, reject and publish.
 * <p>
 * The demo's promise is that a human decides and the patient receives exactly one reply: the
 * original draft and the published text are both recorded, an edit is what the patient sees, and a
 * refused draft leaves the message waiting for a human.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestPropertySource(properties = {
        "app.agent.enabled=true",
        "app.agent.scheduling-enabled=false",
        "app.agent.inbound-token=test-inbound-token",
        "app.agent.outbound-token=test-outbound-token",
        "app.agent.poll-interval-ms=3600000",
        "app.agent.lease=120s",
        "app.agent.request-timeout=10s",
        "app.agent.deadline=30m",
        "app.agent.capability-ttl=5m",
})
class AgentReviewIntegrationTest extends IntegrationTestSupport {

    private static final HttpServer AGENT_STUB;
    private static final String BASE_URL;
    private static final List<String> CAPABILITIES = new CopyOnWriteArrayList<>();

    static {
        try {
            AGENT_STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            AGENT_STUB.createContext("/internal/v1/runs", exchange -> {
                CAPABILITIES.add(exchange.getRequestHeaders().getFirst("X-Agent-Capability"));
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
            });
            AGENT_STUB.start();
            BASE_URL = "http://127.0.0.1:" + AGENT_STUB.getAddress().getPort();
        } catch (IOException e) {
            throw new IllegalStateException("could not start the agent stub", e);
        }
    }

    @DynamicPropertySource
    static void agentUrl(DynamicPropertyRegistry registry) {
        registry.add("app.agent.base-url", () -> BASE_URL);
    }

    @Autowired
    private com.example.medical.module.chat.service.AgentRunService runs;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private com.example.medical.module.chat.service.AgentTextEncryptionBackfill backfill;

    private final com.example.medical.common.config.AesAttributeConverter converter =
            new com.example.medical.common.config.AesAttributeConverter();

    private String patientToken;
    private String doctorToken;

    @BeforeAll
    void authenticate() throws Exception {
        patientToken = patientLogin("patient1", "patient123");
        doctorToken = login("doctor1", "doctor123");
    }

    @AfterAll
    void stop() {
        AGENT_STUB.stop(0);
    }

    @BeforeEach
    void reset() {
        CAPABILITIES.clear();
        jdbc.update("DELETE FROM agent_review_event");
        jdbc.update("DELETE FROM agent_review_decision");
        jdbc.update("DELETE FROM agent_review_claim");
        jdbc.update("DELETE FROM agent_run_result");
        jdbc.update("DELETE FROM agent_run");
        jdbc.update("DELETE FROM message");
        jdbc.update("DELETE FROM chat_conversation");
    }

    @Test
    void anApprovedDraftIsPublishedOnceAndRecordsTheDraftAndTheSender() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.decision").value("APPROVED"))
                .andExpect(jsonPath("$.data.actorId").value(2))
                .andExpect(jsonPath("$.data.publishedMessageId").exists())
                .andExpect(jsonPath("$.data.finalText").value(
                        org.hamcrest.Matchers.containsString("instalments")));

        assertEquals("PUBLISHED", jdbc.queryForObject(
                "SELECT state FROM agent_run WHERE id = ?", String.class, dispatched.runId()));
        Map<String, Object> decision = jdbc.queryForMap(
                "SELECT decision, actor_id, published_message_id, edited, final_text "
                        + "FROM agent_review_decision WHERE run_id = ?", dispatched.runId());
        assertEquals("APPROVED", decision.get("decision"));
        assertEquals(2L, ((Number) decision.get("actor_id")).longValue());
        assertNotNull(decision.get("published_message_id"));
        // The staff-facing line must not reach the patient, and the patient-facing one must.
        String finalText = com.example.medical.common.config.AesCryptoUtil.decrypt(
                (String) decision.get("final_text"));
        assertFalse(finalText.contains("Prepared for staff review"));
        assertTrue(finalText.contains("Nothing sent here is medical advice until a clinician has reviewed it"));

        assertEquals(1, countStaffMessages(100));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_review_decision WHERE run_id = ?", Integer.class,
                dispatched.runId()));
    }

    @Test
    void theEditedTextIsWhatThePatientReceives() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());
        String edit = "Thanks for flagging this - the billing office will call you today.";

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("finalText", edit)))
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.edited").value(true));

        String published = readStaffMessage(100);
        assertTrue(published.startsWith(edit), "the edit is the published content: " + published);
        assertFalse(published.contains("Prepared for staff review"));
        assertTrue(published.contains("Nothing sent here is medical advice until a clinician has reviewed it"));
        // The original draft is still there for the record.
        assertTrue(com.example.medical.common.config.AesCryptoUtil.decrypt(jdbc.queryForObject(
                "SELECT draft FROM agent_run_result WHERE run_id = ?", String.class,
                dispatched.runId())).contains("instalments"));
    }

    @Test
    void concurrentApprovalsPublishExactlyOneReply() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
        List<Integer> statuses;
        try {
            var first = pool.submit(() -> approve(doctorToken, dispatched.runId(), barrier));
            var second = pool.submit(() -> approve(doctorToken, dispatched.runId(), barrier));
            statuses = List.of(
                    first.get(30, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(30, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(200, 409), statuses.stream().sorted().toList());
        assertEquals(1, countStaffMessages(100));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_review_decision WHERE run_id = ?", Integer.class,
                dispatched.runId()));
    }

    @Test
    void aRejectedDraftStaysActionableForAHuman() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("reason", "The invoice question needs a human review")))
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.decision").value("REJECTED"));

        assertEquals("REJECTED", jdbc.queryForObject(
                "SELECT state FROM agent_run WHERE id = ?", String.class, dispatched.runId()));
        assertEquals(0, countStaffMessages(100));
        // The patient's question is still owed an answer, and the queue says so without a draft.
        mockMvc.perform(get("/api/v1/agent/reviews")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].reason").value("REJECTED"))
                .andExpect(jsonPath("$.data[0].draft").doesNotExist());

        mockMvc.perform(post("/api/v1/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "receiverId", 100, "receiverType", "PATIENT",
                                "content", "We are checking the invoice and will call you.")))
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/agent/reviews")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void aDecisionOnARunThatIsNotWaitingIsRefused() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());
        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "no")))
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isConflict());
        assertEquals(0, countStaffMessages(100));
    }

    @Test
    void aPatientCannotDecide() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + patientToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void anUnclaimedRunCannotBeDecided() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isConflict());

        assertEquals("WAITING_REVIEW", jdbc.queryForObject(
                "SELECT state FROM agent_run WHERE id = ?", String.class, dispatched.runId()));
        assertEquals(0, countStaffMessages(100));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_review_decision WHERE run_id = ?", Integer.class,
                dispatched.runId()));
    }

    @Test
    void aColleagueCannotDecideOverTheClaimant() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());
        String adminToken = login("admin", "admin123");

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "no")))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isConflict());

        assertEquals("WAITING_REVIEW", jdbc.queryForObject(
                "SELECT state FROM agent_run WHERE id = ?", String.class, dispatched.runId()));
        assertEquals(0, countStaffMessages(100));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_review_decision WHERE run_id = ?", Integer.class,
                dispatched.runId()));

        // The claimant still can.
        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());
    }

    @Test
    void approvingWithoutAChangeIsNotAnEdit() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.edited").value(false));

        assertEquals(0, jdbc.queryForObject(
                "SELECT edited FROM agent_review_decision WHERE run_id = ?", Integer.class,
                dispatched.runId()));
    }

    @Test
    void theDecisionTableDoesNotStorePatientTextInTheClear() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());
        String marker = "Zxqv-sensitive-marker";
        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("reason", marker + " needs a human")))
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());

        String storedReason = jdbc.queryForObject(
                "SELECT reason FROM agent_review_decision WHERE run_id = ?", String.class,
                dispatched.runId());
        assertFalse(storedReason.contains(marker), "the stored reason must be ciphertext");
        assertTrue(com.example.medical.common.config.AesCryptoUtil.decrypt(storedReason)
                .contains(marker));

        // And the approved text is encrypted too.
        Dispatched second = ready("My invoice looks wrong");
        claim(second.runId());
        mockMvc.perform(post("/api/v1/agent/reviews/" + second.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("finalText", marker + " will call you")))
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());
        String storedFinal = jdbc.queryForObject(
                "SELECT final_text FROM agent_review_decision WHERE run_id = ?", String.class,
                second.runId());
        assertFalse(storedFinal.contains(marker), "the final text must be ciphertext");
        assertTrue(com.example.medical.common.config.AesCryptoUtil.decrypt(storedFinal)
                .contains(marker));
    }

    @Test
    void plaintextRowsFromBeforeEncryptionAreMigratedOnce() {
        jdbc.update("INSERT INTO agent_run_result (id, run_id, intent, risk, requires_clinician, "
                        + "draft, validation_ok, validation_kind) "
                        + "VALUES (900, 901, 'BILLING', 'ROUTINE', 0, 'Legacy plaintext draft', 1, "
                        + "'policy_answer')");
        jdbc.update("INSERT INTO agent_review_decision (id, run_id, decision, final_text, reason, "
                        + "actor_id, edited) VALUES (900, 901, 'REJECTED', NULL, 'Legacy reason', 2, 0)");

        // Before the backfill the converter returns the failure placeholder, which is the bug.
        assertEquals("[DECRYPT_FAILED]", converter.convertToEntityAttribute("Legacy plaintext draft"));

        assertEquals(2, backfill.encryptColumn("agent_run_result", "draft")
                + backfill.encryptColumn("agent_review_decision", "reason"));

        // The entity path returns the original text again, and the raw row is no longer plaintext.
        assertEquals("Legacy plaintext draft", converter.convertToEntityAttribute(
                jdbc.queryForObject("SELECT draft FROM agent_run_result WHERE id = 900", String.class)));
        assertEquals("Legacy reason", converter.convertToEntityAttribute(
                jdbc.queryForObject("SELECT reason FROM agent_review_decision WHERE id = 900",
                        String.class)));
        assertFalse(jdbc.queryForObject("SELECT draft FROM agent_run_result WHERE id = 900",
                String.class).contains("Legacy"));
        assertFalse(jdbc.queryForObject("SELECT reason FROM agent_review_decision WHERE id = 900",
                String.class).contains("Legacy"));

        // A second pass must not encrypt twice.
        assertEquals(0, backfill.encryptColumn("agent_run_result", "draft")
                + backfill.encryptColumn("agent_review_decision", "reason"));
        assertEquals("Legacy plaintext draft", converter.convertToEntityAttribute(
                jdbc.queryForObject("SELECT draft FROM agent_run_result WHERE id = 900", String.class)));
    }

    @Test
    void aProseValueStartingLikeACiphertextIsMigrated() {
        String prose = "01" + "z".repeat(120);
        jdbc.update("INSERT INTO agent_run_result (id, run_id, intent, risk, requires_clinician, "
                        + "draft, validation_ok, validation_kind) "
                        + "VALUES (901, 902, 'BILLING', 'ROUTINE', 0, ?, 1, 'policy_answer')", prose);

        assertEquals(1, backfill.encryptColumn("agent_run_result", "draft"));
        assertEquals(prose, converter.convertToEntityAttribute(jdbc.queryForObject(
                "SELECT draft FROM agent_run_result WHERE id = 901", String.class)));
        assertEquals(0, backfill.encryptColumn("agent_run_result", "draft"));
    }

    @Test
    void aFiveHundredCharacterRejectionReasonIsEncryptedAndReadable() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");
        claim(dispatched.runId());
        String reason = "a".repeat(500);

        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", reason)))
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());

        assertEquals(reason, converter.convertToEntityAttribute(jdbc.queryForObject(
                "SELECT reason FROM agent_review_decision WHERE run_id = ?", String.class,
                dispatched.runId())));
    }

    @Test
    void theQueueCarriesTheToolContextAndKeepsItEncrypted() throws Exception {
        Dispatched dispatched = prepared("When is my next appointment?");
        submitWithTool(dispatched, "Cardiology-Zxqv");

        mockMvc.perform(get("/api/v1/agent/reviews")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].tool.status").value("ok"))
                .andExpect(jsonPath("$.data[0].tool.facts[0].appointmentId").value(900))
                .andExpect(jsonPath("$.data[0].tool.facts[0].department").value("Cardiology-Zxqv"));

        String stored = jdbc.queryForObject(
                "SELECT tool_json FROM agent_run_result WHERE run_id = ?", String.class,
                dispatched.runId());
        assertFalse(stored.contains("Cardiology-Zxqv"), "the tool snapshot must be ciphertext");
        assertTrue(com.example.medical.common.config.AesCryptoUtil.decrypt(stored)
                .contains("Cardiology-Zxqv"));
    }

    @Test
    void aHumanHandoverInTheToolContextIsCarriedWithNoFacts() throws Exception {
        Dispatched dispatched = prepared("When is my next appointment?");
        submitWithTool(dispatched, null);

        mockMvc.perform(get("/api/v1/agent/reviews")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].tool.status").value("needs_human"))
                .andExpect(jsonPath("$.data[0].tool.reason").value("tool_failed"))
                .andExpect(jsonPath("$.data[0].tool.facts.length()").value(0));
    }

    @Test
    void aMalformedToolContextIsRefusedByTheRealEndpoint() throws Exception {
        Dispatched dispatched = prepared("When is my next appointment?");
        java.util.Map<String, Object> fact = java.util.Map.of(
                "appointment_id", 900, "status", 1, "start_time", "2026-11-07T09:00:00",
                "timezone", "America/New_York", "department", "Cardiology");

        java.util.List<java.util.Map<String, Object>> bodies = java.util.List.of(
                // free text in the reason
                java.util.Map.of("name", "get_my_appointments", "status", "needs_human",
                        "reason", "Zxqv synthetic free text", "facts", List.of()),
                // a date that is not a date
                java.util.Map.of("name", "get_my_appointments", "status", "ok",
                        "facts", java.util.List.of(java.util.Map.of(
                                "appointment_id", 900, "status", 1, "start_time", "not-a-date",
                                "timezone", "America/New_York"))),
                // a zone that looks like a zone but is not one
                java.util.Map.of("name", "get_my_appointments", "status", "ok",
                        "facts", java.util.List.of(java.util.Map.of(
                                "appointment_id", 900, "status", 1,
                                "start_time", "2026-11-07T09:00:00",
                                "timezone", "America/Not_A_Zone"))),
                // a date that is shaped correctly but does not exist
                java.util.Map.of("name", "get_my_appointments", "status", "ok",
                        "facts", java.util.List.of(java.util.Map.of(
                                "appointment_id", 900, "status", 1,
                                "start_time", "2026-02-30T09:00:00", "timezone", "UTC"))),
                // clinical text among the facts
                java.util.Map.of("name", "get_my_appointments", "status", "ok",
                        "facts", java.util.List.of(java.util.Map.of(
                                "appointment_id", 900, "status", 1,
                                "start_time", "2026-11-07T09:00:00",
                                "timezone", "America/New_York", "chief_complaint", "chest pain"))));

        for (java.util.Map<String, Object> tool : bodies) {
            mockMvc.perform(post("/api/v1/internal/agent/runs/" + dispatched.runId() + "/results")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(toolBody(dispatched, tool)))
                            .header("X-Agent-Service-Token", "test-inbound-token")
                            .header("X-Agent-Capability", dispatched.capability()))
                    .andExpect(status().isBadRequest());
        }
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_run_result WHERE run_id = ?", Integer.class,
                dispatched.runId()));
    }

    @Test
    void anUnknownFieldCannotBeUnmarkedByTheRequestBody() throws Exception {
        Dispatched dispatched = prepared("When is my next appointment?");
        // Ordered so the extra field comes first and the attempted un-mark second.
        java.util.Map<String, Object> tool = new java.util.LinkedHashMap<>();
        tool.put("name", "get_my_appointments");
        tool.put("status", "ok");
        tool.put("chief_complaint", "chest pain");
        tool.put("unknown_field", false);
        tool.put("facts", List.of());

        mockMvc.perform(post("/api/v1/internal/agent/runs/" + dispatched.runId() + "/results")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(toolBody(dispatched, tool)))
                        .header("X-Agent-Service-Token", "test-inbound-token")
                        .header("X-Agent-Capability", dispatched.capability()))
                .andExpect(status().isBadRequest());

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_run_result WHERE run_id = ?", Integer.class,
                dispatched.runId()));
    }

    @Test
    void aUtcFactIsAccepted() throws Exception {
        Dispatched dispatched = prepared("When is my next appointment?");
        submitWithTool(dispatched, "Cardiology", "UTC");

        mockMvc.perform(get("/api/v1/agent/reviews")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].tool.facts[0].timezone").value("UTC"));
    }

    @Test
    void aHandoverWithFactsIsRefused() throws Exception {
        Dispatched dispatched = prepared("When is my next appointment?");
        mockMvc.perform(post("/api/v1/internal/agent/runs/" + dispatched.runId() + "/results")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(toolBody(dispatched,
                                java.util.Map.of("name", "get_my_appointments", "status",
                                        "needs_human", "reason", "tool_failed",
                                        "facts", List.of(java.util.Map.of(
                                                "appointment_id", 900, "status", 1,
                                                "start_time", "2026-11-07T09:00:00",
                                                "timezone", "America/New_York"))))))
                        .header("X-Agent-Service-Token", "test-inbound-token")
                        .header("X-Agent-Capability", dispatched.capability()))
                .andExpect(status().isBadRequest());

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_run_result WHERE run_id = ?", Integer.class,
                dispatched.runId()));
    }

    @Test
    void reviewEventsReturnChronologicalTrailForRun() throws Exception {
        Dispatched dispatched = ready("My invoice looks wrong");

        mockMvc.perform(get("/api/v1/agent/reviews/" + dispatched.runId() + "/events")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        // Attempt approval before claiming: AgentReviewController records DENIED / APPROVED_409.
        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isConflict());

        claim(dispatched.runId());
        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/agent/reviews/" + dispatched.runId() + "/events")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").exists())
                .andExpect(jsonPath("$.data[0].runId").value(dispatched.runId()))
                .andExpect(jsonPath("$.data[0].action").value("DENIED"))
                .andExpect(jsonPath("$.data[0].actorType").value("STAFF"))
                .andExpect(jsonPath("$.data[0].actorId").value(2))
                .andExpect(jsonPath("$.data[0].detail").value("APPROVED_409"))
                .andExpect(jsonPath("$.data[0].createTime").exists())
                .andExpect(jsonPath("$.data[1].id").exists())
                .andExpect(jsonPath("$.data[1].runId").value(dispatched.runId()))
                .andExpect(jsonPath("$.data[1].action").value("APPROVED"))
                .andExpect(jsonPath("$.data[1].actorType").value("STAFF"))
                .andExpect(jsonPath("$.data[1].actorId").value(2))
                .andExpect(jsonPath("$.data[1].detail").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data[1].createTime").exists());

        Dispatched rejectedRun = ready("Another billing question");
        claim(rejectedRun.runId());
        mockMvc.perform(post("/api/v1/agent/reviews/" + rejectedRun.runId() + "/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "Outdated policy")))
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());

        // Events remain isolated per run.
        mockMvc.perform(get("/api/v1/agent/reviews/" + dispatched.runId() + "/events")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));

        mockMvc.perform(get("/api/v1/agent/reviews/" + rejectedRun.runId() + "/events")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].runId").value(rejectedRun.runId()))
                .andExpect(jsonPath("$.data[0].action").value("REJECTED"))
                .andExpect(jsonPath("$.data[0].actorType").value("STAFF"))
                .andExpect(jsonPath("$.data[0].actorId").value(2))
                .andExpect(jsonPath("$.data[0].detail").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void reviewEventsCapReturnedRowsAtMaxEvents() throws Exception {
        Dispatched dispatched = ready("Cap test");
        for (int i = 0; i < 205; i++) {
            jdbc.update("INSERT INTO agent_review_event (run_id, action, actor_id, detail) "
                            + "VALUES (?, 'DENIED', 2, 'APPROVED_409')",
                    dispatched.runId());
        }
        claim(dispatched.runId());
        mockMvc.perform(post("/api/v1/agent/reviews/" + dispatched.runId() + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/agent/reviews/" + dispatched.runId() + "/events")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(200))
                .andExpect(jsonPath("$.data[0].action").value("DENIED"))
                .andExpect(jsonPath("$.data[199].action").value("APPROVED"));
    }

    @Test
    void reviewEventsReturnNotFoundForUnknownRun() throws Exception {
        mockMvc.perform(get("/api/v1/agent/reviews/999999/events")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isNotFound());
    }

    private java.util.Map<String, Object> toolBody(Dispatched dispatched,
                                                   java.util.Map<String, Object> tool) {
        long generation = jdbc.queryForObject(
                "SELECT execution_generation FROM agent_run WHERE id = ?", Long.class,
                dispatched.runId());
        return java.util.Map.of(
                "contract_version", "v1", "run_id", dispatched.runId(), "generation", generation,
                "intent", "APPOINTMENT", "risk", "ROUTINE", "requires_clinician", false,
                "draft", "A member of the care team will reply.\n\n"
                        + "Prepared for staff review; not medical advice.",
                "citations", List.of(),
                "validation", java.util.Map.of("ok", true, "kind", "routing_summary",
                        "reasons", List.of(), "rejected_reasons", List.of()),
                "tool", tool);
    }

    private void submitWithTool(Dispatched dispatched, String department) throws Exception {
        submitWithTool(dispatched, department, "America/New_York");
    }

    private void submitWithTool(Dispatched dispatched, String department, String timezone)
            throws Exception {
        long runId = dispatched.runId();
        long generation = jdbc.queryForObject(
                "SELECT execution_generation FROM agent_run WHERE id = ?", Long.class, runId);
        java.util.Map<String, Object> tool = department == null
                ? java.util.Map.of("name", "get_my_appointments", "status", "needs_human",
                        "reason", "tool_failed", "facts", List.of())
                : java.util.Map.of("name", "get_my_appointments", "status", "ok", "facts",
                        List.of(java.util.Map.of(
                                "appointment_id", 900, "status", 1,
                                "start_time", "2026-11-07T09:00:00",
                                "timezone", timezone, "duration_minutes", 30,
                                "provider_name", "Dr. Sarah Mitchell", "department", department)));
        mockMvc.perform(post("/api/v1/internal/agent/runs/" + runId + "/results")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "contract_version", "v1", "run_id", runId, "generation", generation,
                                "intent", "APPOINTMENT", "risk", "ROUTINE",
                                "requires_clinician", false,
                                "draft", "A member of the care team will reply.\n\n"
                                        + "Prepared for staff review; not medical advice.",
                                "citations", List.of(),
                                "validation", Map.of("ok", true, "kind", "routing_summary",
                                        "reasons", List.of(), "rejected_reasons", List.of()),
                                "tool", tool)))
                        .header("X-Agent-Service-Token", "test-inbound-token")
                        .header("X-Agent-Capability", dispatched.capability()))
                .andExpect(status().isOk());
    }

    /** A run waiting for its worker, so a test can submit its own result shape. */
    private Dispatched prepared(String content) throws Exception {
        MvcResult sent = mockMvc.perform(post("/api/v1/patient/me/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("receiverId", 2, "content", content)))
                        .header("Authorization", "Bearer " + patientToken))
                .andExpect(status().isOk())
                .andReturn();
        long messageId = objectMapper.readTree(sent.getResponse().getContentAsString())
                .get("data").get("id").asLong();
        runs.dispatchDue();
        Long runId = jdbc.queryForObject(
                "SELECT id FROM agent_run WHERE message_id = ?", Long.class, messageId);
        return new Dispatched(messageId, runId, CAPABILITIES.get(CAPABILITIES.size() - 1));
    }

    // ── helpers ─────────────────────────────────────────────────────

    private record Dispatched(long messageId, long runId, String capability) { }

    private int approve(String token, long runId, java.util.concurrent.CyclicBarrier barrier)
            throws Exception {
        barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
        return mockMvc.perform(post("/api/v1/agent/reviews/" + runId + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getStatus();
    }

    /** Message content is PHI-encrypted at rest, so read it back through the cipher. */
    private String readStaffMessage(long patientId) {
        String stored = jdbc.queryForObject(
                "SELECT content FROM message WHERE receiver_id = ? AND sender_type = 'STAFF' "
                        + "ORDER BY id DESC LIMIT 1", String.class, patientId);
        return com.example.medical.common.config.AesCryptoUtil.decrypt(stored);
    }

    private int countStaffMessages(long patientId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM message WHERE receiver_id = ? AND sender_type = 'STAFF'",
                Integer.class, patientId);
    }

    /** Claims the run as the reviewing doctor, which every decision now requires. */
    private void claim(long runId) throws Exception {
        mockMvc.perform(post("/api/v1/agent/reviews/" + runId + "/claim")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isOk());
    }

    private Dispatched ready(String content) throws Exception {
        MvcResult sent = mockMvc.perform(post("/api/v1/patient/me/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("receiverId", 2, "content", content)))
                        .header("Authorization", "Bearer " + patientToken))
                .andExpect(status().isOk())
                .andReturn();
        long messageId = objectMapper.readTree(sent.getResponse().getContentAsString())
                .get("data").get("id").asLong();
        runs.dispatchDue();
        Long runId = jdbc.queryForObject(
                "SELECT id FROM agent_run WHERE message_id = ?", Long.class, messageId);
        String capability = CAPABILITIES.get(CAPABILITIES.size() - 1);
        long generation = jdbc.queryForObject(
                "SELECT execution_generation FROM agent_run WHERE id = ?", Long.class, runId);

        mockMvc.perform(post("/api/v1/internal/agent/runs/" + runId + "/results")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "contract_version", "v1",
                                "run_id", runId,
                                "generation", generation,
                                "intent", "BILLING",
                                "risk", "ROUTINE",
                                "requires_clinician", false,
                                "draft", "A balance can be paid in instalments by agreement "
                                        + "[chunk:billing-and-insurance:1:002].\n\n"
                                        + "Prepared for staff review; not medical advice.",
                                "citations", List.of(Map.of(
                                        "chunk_id", "billing-and-insurance:1:002",
                                        "document_id", "billing-and-insurance",
                                        "document_version", 1,
                                        "title", "Billing and insurance policy",
                                        "heading_path", List.of("Payment plans"),
                                        "content_hash", "a".repeat(64))),
                                "validation", Map.of("ok", true, "kind", "policy_answer",
                                        "reasons", List.of(), "rejected_reasons", List.of()))))
                        .header("X-Agent-Service-Token", "test-inbound-token")
                        .header("X-Agent-Capability", capability))
                .andExpect(status().isOk());
        return new Dispatched(messageId, runId, capability);
    }
}
