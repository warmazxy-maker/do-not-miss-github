package com.donotmiss.backend.capabilityv2;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;
import java.time.LocalDate;

/** One growth record whose reflection was edited and whose V2 scores must follow (PROBLEM_LOG 079). */
@Entity
@Table(name = "capability_reflection_corrections")
public class ReflectionCorrectionEntity {
    public enum Status { WAITING, DISPATCHED, DONE, DEFERRED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "record_id", nullable = false)
    private Long recordId;

    @Column(name = "user_id", nullable = false, length = 80)
    private String userId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(name = "process_after", nullable = false)
    private Instant processAfter;

    @Column(name = "day_key")
    private LocalDate dayKey;

    @Column(name = "day_count", nullable = false)
    private int dayCount;

    @Column(name = "total_count", nullable = false)
    private int totalCount;

    @Column(name = "last_outcome", length = 300)
    private String lastOutcome;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public static ReflectionCorrectionEntity create(Long recordId, String userId) {
        ReflectionCorrectionEntity entity = new ReflectionCorrectionEntity();
        entity.recordId = recordId;
        entity.userId = userId;
        entity.status = Status.WAITING;
        return entity;
    }

    @PrePersist
    void prePersist() {
        Instant now = Instant.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void preUpdate() {
        updatedAt = Instant.now();
    }

    public Long getId() { return id; }
    public Long getRecordId() { return recordId; }
    public String getUserId() { return userId; }
    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }
    public Instant getProcessAfter() { return processAfter; }
    public void setProcessAfter(Instant processAfter) { this.processAfter = processAfter; }
    public LocalDate getDayKey() { return dayKey; }
    public void setDayKey(LocalDate dayKey) { this.dayKey = dayKey; }
    public int getDayCount() { return dayCount; }
    public void setDayCount(int dayCount) { this.dayCount = dayCount; }
    public int getTotalCount() { return totalCount; }
    public void setTotalCount(int totalCount) { this.totalCount = totalCount; }
    public String getLastOutcome() { return lastOutcome; }
    public void setLastOutcome(String lastOutcome) {
        this.lastOutcome = lastOutcome == null || lastOutcome.length() <= 300 ? lastOutcome : lastOutcome.substring(0, 300);
    }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
