package com.example.medical.module.chat.service;

import com.example.medical.module.chat.entity.AgentReviewEvent;
import com.example.medical.module.chat.repository.AgentReviewEventRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Writes and reads review events; a refused action must survive the transaction that refused it. */
@Service
@RequiredArgsConstructor
public class AgentReviewEventService {

    static final int MAX_EVENTS = 200;

    private final AgentReviewEventRepository events;

    @Transactional(readOnly = true)
    public List<AgentReviewEvent> listByRun(Long runId) {
        List<AgentReviewEvent> latest = new ArrayList<>(
                events.findByRunIdOrderByIdDesc(runId, PageRequest.of(0, MAX_EVENTS)));
        Collections.reverse(latest);
        return latest;
    }

    /**
     * A successful decision's event is part of that decision: if the decision rolls back, the event
     * must roll back with it, or the log claims an approval that never happened (Round 57.3 review).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordDecision(Long runId, String action, Long actorId) {
        save(runId, action, ChatService.STAFF, actorId, null);
    }

    /**
     * A refused or failed action has no outer transaction to join (it may have rolled back), so its
     * event is written on its own. The detail is a fixed classification, never the exception text or
     * the rejection reason: those live in the encrypted decision row (Round 57.3 review).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRefusal(Long runId, String action, Long actorId, String classification) {
        save(runId, action, ChatService.STAFF, actorId, classification);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRefusal(Long runId, String action, String actorType, Long actorId,
                              String classification) {
        save(runId, action, actorType, actorId, classification);
    }

    private void save(Long runId, String action, String actorType, Long actorId, String detail) {
        AgentReviewEvent event = new AgentReviewEvent();
        event.setRunId(runId);
        event.setAction(action);
        event.setActorType(actorType);
        event.setActorId(actorId);
        event.setDetail(detail);
        events.save(event);
    }
}
