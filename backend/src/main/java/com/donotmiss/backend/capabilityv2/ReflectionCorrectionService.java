package com.donotmiss.backend.capabilityv2;

import com.donotmiss.backend.achievement.AchievementRecordEntity;
import com.donotmiss.backend.achievement.AchievementRecordRepository;
import com.donotmiss.backend.mq.DomainEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Queue between "a student saved an edited reflection" and "V2 corrects the scores" (PROBLEM_LOG 079).
 *
 * <p>Agreed rules: nothing happens when the content did not change; saves within the quiet period
 * (10 minutes) become one correction, made with the last text; each record is corrected at most
 * three times a Tokyo day, and further edits wait for the next day instead of being lost.
 * Dispatching re-sends the record to the existing assessment queue; the assessment then sends the
 * V2 message, and V2 tells this queue how it went through {@link #recordOutcome}.</p>
 */
@Service
public class ReflectionCorrectionService {
    public enum Outcome { CORRECTED, NOTHING_TO_CORRECT, DEFERRED }

    private static final Logger log = LoggerFactory.getLogger(ReflectionCorrectionService.class);
    private static final EnumSet<ReflectionCorrectionEntity.Status> DUE =
            EnumSet.of(ReflectionCorrectionEntity.Status.WAITING, ReflectionCorrectionEntity.Status.DEFERRED);
    /** A dispatched correction that never heard back (assessment failed, model gave up) is retried. */
    private static final Duration STUCK_AFTER = Duration.ofHours(3);
    private static final Duration DEFER_DELAY = Duration.ofHours(1);

    private final ReflectionCorrectionRepository repository;
    private final AchievementRecordRepository recordRepository;
    private final CapabilityEvidenceInputService evidenceInputService;
    private final CapabilityV2ScoringService scoringService;
    private final DomainEventPublisher publisher;
    private final UserCapabilityStateRepository stateRepository;
    private final CapabilityV2Replayer replayer;
    private final TransactionTemplate transactions;
    private final Duration quietPeriod;
    private final int dailyLimit;
    private final ZoneId zone;
    private final String backfillMode;

    public ReflectionCorrectionService(ReflectionCorrectionRepository repository,
                                       AchievementRecordRepository recordRepository,
                                       CapabilityEvidenceInputService evidenceInputService,
                                       CapabilityV2ScoringService scoringService,
                                       DomainEventPublisher publisher,
                                       UserCapabilityStateRepository stateRepository,
                                       CapabilityV2Replayer replayer,
                                       PlatformTransactionManager transactionManager,
                                       @Value("${app.capability.correction.quiet-minutes:10}") long quietMinutes,
                                       @Value("${app.capability.correction.daily-limit:3}") int dailyLimit,
                                       @Value("${app.mcp.default-timezone:Asia/Tokyo}") String timezone,
                                       @Value("${app.capability.correction.backfill:off}") String backfillMode) {
        this.repository = repository;
        this.recordRepository = recordRepository;
        this.evidenceInputService = evidenceInputService;
        this.scoringService = scoringService;
        this.publisher = publisher;
        this.stateRepository = stateRepository;
        this.replayer = replayer;
        this.transactions = new TransactionTemplate(transactionManager);
        this.quietPeriod = Duration.ofMinutes(Math.max(0, quietMinutes));
        this.dailyLimit = Math.max(1, dailyLimit);
        this.zone = ZoneId.of(timezone);
        this.backfillMode = backfillMode == null ? "off" : backfillMode.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Called in the transaction that saves the edited reflection. Each save restarts the quiet period,
     * so a student polishing a text for a few minutes causes one correction, not five.
     */
    public void request(Long recordId, String userId) {
        request(recordId, userId, quietPeriod);
    }

    private void request(Long recordId, String userId, Duration delay) {
        if (recordId == null || userId == null) {
            return;
        }
        ReflectionCorrectionEntity entity = repository.findByRecordId(recordId)
                .orElseGet(() -> ReflectionCorrectionEntity.create(recordId, userId));
        entity.setStatus(ReflectionCorrectionEntity.Status.WAITING);
        entity.setProcessAfter(Instant.now().plus(delay));
        entity.setLastOutcome("等待合并：最后一次修改后 " + delay.toMinutes() + " 分钟处理");
        repository.save(entity);
    }

    @Scheduled(initialDelayString = "${app.capability.correction.initial-delay-ms:40000}",
            fixedDelayString = "${app.capability.correction.delay-ms:60000}")
    public void dispatchDue() {
        Instant now = Instant.now();
        List<ReflectionCorrectionEntity> due = new ArrayList<>(
                repository.findTop50ByStatusInAndProcessAfterLessThanEqualOrderByProcessAfterAsc(DUE, now));
        due.addAll(repository.findTop50ByStatusInAndProcessAfterLessThanEqualOrderByProcessAfterAsc(
                EnumSet.of(ReflectionCorrectionEntity.Status.DISPATCHED), now.minus(STUCK_AFTER)));
        for (ReflectionCorrectionEntity candidate : due) {
            try {
                transactions.executeWithoutResult(status -> dispatch(candidate.getId(), now));
            } catch (RuntimeException exception) {
                log.warn("Reflection correction dispatch failed. recordId={}, reason={}",
                        candidate.getRecordId(), exception.getMessage());
            }
        }
    }

    private void dispatch(Long id, Instant now) {
        ReflectionCorrectionEntity entity = repository.findById(id).orElse(null);
        if (entity == null || entity.getProcessAfter().isAfter(now)) {
            return;
        }
        LocalDate today = LocalDate.ofInstant(now, zone);
        if (!today.equals(entity.getDayKey())) {
            entity.setDayKey(today);
            entity.setDayCount(0);
        }
        if (entity.getDayCount() >= dailyLimit) {
            entity.setStatus(ReflectionCorrectionEntity.Status.WAITING);
            entity.setProcessAfter(today.plusDays(1).atStartOfDay(zone).toInstant());
            entity.setLastOutcome("今天已更正 " + dailyLimit + " 次，明天再处理最新的心得");
            repository.save(entity);
            return;
        }
        entity.setDayCount(entity.getDayCount() + 1);
        entity.setTotalCount(entity.getTotalCount() + 1);
        entity.setStatus(ReflectionCorrectionEntity.Status.DISPATCHED);
        // The processing time doubles as "sent at", so a lost answer can be noticed and retried.
        entity.setProcessAfter(now);
        entity.setLastOutcome("已重新提交评估");
        repository.save(entity);
        // Through the outbox, in this transaction: the dispatch and the message commit together.
        publisher.publishAbilityEvidenceAssessment(entity.getRecordId(), entity.getUserId());
    }

    /** V2's answer for one growth record. Ignored when the student edited again in the meantime. */
    public void recordOutcome(Long recordId, Outcome outcome, String detail) {
        if (recordId == null) {
            return;
        }
        try {
            transactions.executeWithoutResult(status -> repository.findByRecordId(recordId).ifPresent(entity -> {
                if (entity.getStatus() != ReflectionCorrectionEntity.Status.DISPATCHED) {
                    return;
                }
                if (outcome == Outcome.DEFERRED) {
                    entity.setStatus(ReflectionCorrectionEntity.Status.DEFERRED);
                    entity.setProcessAfter(Instant.now().plus(DEFER_DELAY));
                    // Waiting for a review is not the student's doing, so it does not use up today's corrections.
                    entity.setDayCount(Math.max(0, entity.getDayCount() - 1));
                } else {
                    entity.setStatus(ReflectionCorrectionEntity.Status.DONE);
                }
                entity.setLastOutcome(detail);
                repository.save(entity);
            }));
        } catch (RuntimeException exception) {
            // Bookkeeping only; the scores are already right.
            log.warn("Could not record reflection correction outcome. recordId={}, reason={}", recordId, exception.getMessage());
        }
    }

    /**
     * One-time catch-up for records edited before this fix: finds growth records whose V2 scores
     * were computed from older content. {@code dry-run} only logs them; {@code run} queues them
     * (they then go through the same quiet period and daily limit). Without a model call.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void backfillOnStartup() {
        if (!backfillMode.equals("dry-run") && !backfillMode.equals("run")) {
            return;
        }
        if (backfillMode.equals("dry-run")) {
            checkReplay();
        }
        List<Long> stale = staleRecordIds();
        log.info("Reflection correction backfill ({}): {} record(s) scored from older content: {}",
                backfillMode, stale.size(), stale);
        if (backfillMode.equals("run")) {
            for (Long recordId : stale) {
                recordRepository.findById(recordId).ifPresent(record ->
                        transactions.executeWithoutResult(status -> request(record.getId(), record.getUserId(), Duration.ZERO)));
            }
        }
    }

    /**
     * Read-only safety check: replaying every bucket from its audits must land on the stored scores.
     * If it does not, a correction would also move scores that have nothing to do with the edit.
     */
    public void checkReplay() {
        int checked = 0;
        List<String> mismatches = new ArrayList<>();
        for (UserCapabilityStateEntity state : stateRepository.findAll()) {
            CapabilityV2Replayer.Plan plan = replayer.plan(state.getUserId(), state.getBucketId());
            checked++;
            if (!plan.before().sameAs(plan.after()) || plan.changedSteps() > 0) {
                mismatches.add(state.getUserId() + "/" + state.getBucketId() + " stored=" + plan.before()
                        + " replayed=" + plan.after() + " changedSteps=" + plan.changedSteps());
            }
        }
        log.info("Capability replay check: {} bucket(s) checked, {} mismatch(es)", checked, mismatches.size());
        mismatches.forEach(line -> log.warn("Replay mismatch: {}", line));
    }

    public List<Long> staleRecordIds() {
        List<Long> stale = new ArrayList<>();
        for (AchievementRecordEntity record : recordRepository.findAll()) {
            try {
                CapabilityEvidenceInput evidence = evidenceInputService.fromAchievement(record.getId(), record.getUserId());
                if (scoringService.ledgerState(evidence) == CapabilityV2ScoringService.LedgerState.CHANGED) {
                    stale.add(record.getId());
                }
            } catch (RuntimeException exception) {
                log.debug("Skipped record {} in backfill: {}", record.getId(), exception.getMessage());
            }
        }
        return stale;
    }

    public long openCount() {
        return repository.countByStatusIn(EnumSet.of(ReflectionCorrectionEntity.Status.WAITING,
                ReflectionCorrectionEntity.Status.DISPATCHED, ReflectionCorrectionEntity.Status.DEFERRED));
    }

    public static boolean reflectionChanged(String oldDid, String oldLearned, String newDid, String newLearned) {
        return !Objects.equals(normalize(oldDid), normalize(newDid))
                || !Objects.equals(normalize(oldLearned), normalize(newLearned));
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
