package com.example.medical.module.chat.dto.agent;

import com.example.medical.module.chat.entity.AgentReviewEvent;
import lombok.Data;

import java.time.LocalDateTime;

/** Read-only view of one audit trail entry in {@code agent_review_event} (Round 60.1). */
@Data
public class ReviewEventVO {

    private Long id;
    private Long runId;
    private String action;
    private String actorType;
    private Long actorId;
    private String detail;
    private LocalDateTime createTime;

    public static ReviewEventVO fromEntity(AgentReviewEvent entity) {
        ReviewEventVO vo = new ReviewEventVO();
        vo.setId(entity.getId());
        vo.setRunId(entity.getRunId());
        vo.setAction(entity.getAction());
        vo.setActorType(entity.getActorType());
        vo.setActorId(entity.getActorId());
        vo.setDetail(entity.getDetail());
        vo.setCreateTime(entity.getCreateTime());
        return vo;
    }
}
