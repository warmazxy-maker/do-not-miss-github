package com.donotmiss.backend.capabilityv2;

import com.donotmiss.backend.abilityscore.AbilityEvidenceSourceType;
import com.donotmiss.backend.abilityscore.AbilityScoreCalculator;
import com.donotmiss.backend.abilityscore.AbilityScoringModels;
import com.donotmiss.backend.abilityscore.JudgeDecision;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Rebuilds one bucket's score from its evidence, in the order the evidence was scored (PROBLEM_LOG 079).
 *
 * <p>Scores are cumulative: how much one piece of evidence adds depends on the score before it.
 * So when a piece of evidence in the middle changes, everything after it must be recomputed.
 * Every score audit stores all inputs of the Java formula, so the replay starts from an empty
 * bucket and runs {@link AbilityScoreCalculator} again over the active evidence. No model is called.</p>
 *
 * <p>Rank follows the same rules as live scoring ({@link RankPromotionPolicy}), and a passed
 * promotion review unlocks the rank the score earns at the time it passed. Because the replay
 * starts from nothing, a correction can lower a rank; live scoring still never demotes.</p>
 */
@Component
public class CapabilityV2Replayer {
    static final BigDecimal DEFAULT_PROFILE_CONFIDENCE = new BigDecimal("0.5000");
    private static final BigDecimal TOLERANCE = new BigDecimal("0.0001");
    /** One value per tier of {@link AbilityScoreCalculator#profileConfidenceMultiplier}. */
    private static final List<BigDecimal> PROFILE_TIERS = List.of(
            new BigDecimal("0.5000"), new BigDecimal("0.3000"), new BigDecimal("0.7000"),
            new BigDecimal("0.1000"), new BigDecimal("0.9000"));
    private static final TypeReference<Map<String, Object>> OBJECT_MAP = new TypeReference<>() {
    };

    private final AbilityScoreCalculator calculator;
    private final RankPromotionPolicy rankPolicy;
    private final UserCapabilityStateRepository stateRepository;
    private final CapabilityEvidenceLinkRepository linkRepository;
    private final CapabilityScoreAuditRepository auditRepository;
    private final CapabilityPromotionReviewRepository reviewRepository;
    private final ObjectMapper objectMapper;

    public CapabilityV2Replayer(AbilityScoreCalculator calculator,
                                RankPromotionPolicy rankPolicy,
                                UserCapabilityStateRepository stateRepository,
                                CapabilityEvidenceLinkRepository linkRepository,
                                CapabilityScoreAuditRepository auditRepository,
                                CapabilityPromotionReviewRepository reviewRepository,
                                ObjectMapper objectMapper) {
        this.calculator = calculator;
        this.rankPolicy = rankPolicy;
        this.stateRepository = stateRepository;
        this.linkRepository = linkRepository;
        this.auditRepository = auditRepository;
        this.reviewRepository = reviewRepository;
        this.objectMapper = objectMapper;
    }

    /** True when a promotion review is in progress on the bucket; a correction then waits. */
    public boolean reviewOpen(String userId, Long bucketId) {
        return reviewRepository.findByOpenKey(CapabilityPromotionReviewEntity.openKeyFor(userId, bucketId)).isPresent();
    }

    /** Computes the replay without writing anything. */
    public Plan plan(String userId, Long bucketId) {
        UserCapabilityStateEntity state = stateRepository.findByUserIdAndBucketId(userId, bucketId).orElse(null);
        List<CapabilityEvidenceLinkEntity> links = linkRepository
                .findByUserIdAndBucketIdOrderByCreatedAtAscIdAsc(userId, bucketId).stream()
                .filter(link -> link.getStatus() == CapabilityEvidenceLinkStatus.SCORED
                        || link.getStatus() == CapabilityEvidenceLinkStatus.REVIEW_REQUIRED)
                .toList();
        // Ascending order: a later audit row for the same link replaces the earlier one.
        Map<Long, CapabilityScoreAuditEntity> auditByLink = new LinkedHashMap<>();
        auditRepository.findByUserIdAndBucketIdOrderByCreatedAtAscIdAsc(userId, bucketId)
                .forEach(audit -> auditByLink.put(audit.getEvidenceLinkId(), audit));
        Deque<CapabilityPromotionReviewEntity> passed = reviewRepository
                .findByUserIdAndBucketIdOrderByCreatedAtAscIdAsc(userId, bucketId).stream()
                .filter(review -> review.getDecision() == JudgeDecision.PASS && review.getCompletedAt() != null)
                .sorted(Comparator.comparing(CapabilityPromotionReviewEntity::getCompletedAt))
                .collect(Collectors.toCollection(ArrayDeque::new));

        Cursor cursor = new Cursor();
        List<Step> steps = new ArrayList<>();
        for (CapabilityEvidenceLinkEntity link : links) {
            CapabilityScoreAuditEntity audit = auditByLink.get(link.getId());
            if (audit == null) {
                continue;
            }
            applyReviewsUntil(passed, link.getCreatedAt(), cursor);
            Map<String, Object> factors = readMap(audit.getFactorSnapshotJson());
            BigDecimal profileConfidence = profileConfidence(audit, factors);
            AbilityScoringModels.ScoreOutput output = calculator.calculate(input(cursor, profileConfidence, factors));
            CapabilityEvidenceLinkStatus status = rankPolicy.startsHold(
                    cursor.rank, output.oldAbilityScore(), output.newAbilityScore())
                    ? CapabilityEvidenceLinkStatus.REVIEW_REQUIRED
                    : CapabilityEvidenceLinkStatus.SCORED;
            steps.add(new Step(link, audit, output, status, profileConfidence, changed(audit, link, output, status)));
            cursor.experience = output.newExperienceScore();
            cursor.ability = output.newAbilityScore();
            cursor.uncertainty = output.newAbilityUncertainty();
            cursor.rank = rankPolicy.nextAppliedRank(cursor.rank, output.proposedRank());
            cursor.count++;
        }
        applyReviewsUntil(passed, null, cursor);

        Snapshot before = state == null ? Snapshot.EMPTY : Snapshot.of(state);
        Snapshot after = new Snapshot(cursor.experience, cursor.ability, cursor.uncertainty, cursor.rank, cursor.count);
        return new Plan(userId, bucketId, state, List.copyOf(steps), before, after);
    }

    /** Writes a plan: changed audits and links, then the bucket state. Call inside a transaction. */
    public Plan apply(Plan plan, Long runId) {
        for (Step step : plan.steps()) {
            if (!step.changed()) {
                continue;
            }
            CapabilityScoreAuditEntity audit = step.audit();
            Map<String, Object> factors = new LinkedHashMap<>(readMap(audit.getFactorSnapshotJson()));
            factors.put("profileConfidence", step.profileConfidence());
            List<Object> history = new ArrayList<>();
            if (factors.get("replays") instanceof List<?> earlier) {
                history.addAll(earlier);
            }
            Map<String, Object> previous = new LinkedHashMap<>();
            previous.put("replayedAt", Instant.now().toString());
            previous.put("replayRunId", runId);
            previous.put("oldExperienceScore", audit.getOldExperienceScore());
            previous.put("experienceGain", audit.getExperienceGain());
            previous.put("newExperienceScore", audit.getNewExperienceScore());
            previous.put("oldAbilityScore", audit.getOldAbilityScore());
            previous.put("newAbilityScore", audit.getNewAbilityScore());
            previous.put("status", audit.getStatus());
            history.add(previous);
            factors.put("replays", history);

            AbilityScoringModels.ScoreOutput output = step.output();
            audit.setOldExperienceScore(output.oldExperienceScore());
            audit.setExperienceGain(output.verifiedExperienceGain());
            audit.setNewExperienceScore(output.newExperienceScore());
            audit.setOldAbilityScore(output.oldAbilityScore());
            audit.setNewAbilityScore(output.newAbilityScore());
            audit.setOldAbilityUncertainty(output.oldAbilityUncertainty());
            audit.setNewAbilityUncertainty(output.newAbilityUncertainty());
            audit.setStatus(step.status().name());
            audit.setFactorSnapshotJson(toJson(factors));
            auditRepository.save(audit);
            if (step.link().getStatus() != step.status()) {
                step.link().setStatus(step.status());
                linkRepository.save(step.link());
            }
        }
        UserCapabilityStateEntity state = plan.state();
        if (state != null) {
            Snapshot after = plan.after();
            state.setExperienceScore(after.experience());
            state.setAbilityScore(after.ability());
            state.setAbilityUncertainty(after.uncertainty());
            state.setRankName(after.rank());
            state.setEvidenceCount(after.evidenceCount());
            stateRepository.save(state);
        }
        return plan;
    }

    private AbilityScoringModels.ScoreInput input(Cursor cursor, BigDecimal profileConfidence, Map<String, Object> factors) {
        return new AbilityScoringModels.ScoreInput(
                cursor.experience,
                cursor.ability,
                cursor.uncertainty,
                cursor.rank,
                profileConfidence,
                decimal(factors.get("activityDifficulty")),
                decimal(factors.get("completionQuality")),
                decimal(factors.get("personalContribution")),
                decimal(factors.get("personalContributionConfidence")),
                decimal(factors.get("dimensionRelevance")),
                decimal(factors.get("evidenceQuality")),
                decimal(factors.get("assessmentConfidence")),
                decimal(factors.get("novelty")),
                sourceType(factors.get("sourceType"))
        );
    }

    /**
     * Audits written before this change did not store the profile confidence. The formula only uses
     * it through five multiplier tiers, so the tier that reproduces the stored gain is the one used.
     */
    private BigDecimal profileConfidence(CapabilityScoreAuditEntity audit, Map<String, Object> factors) {
        BigDecimal stored = decimal(factors.get("profileConfidence"));
        if (factors.get("profileConfidence") != null) {
            return stored;
        }
        Cursor original = new Cursor();
        original.experience = zeroIfNull(audit.getOldExperienceScore());
        original.ability = zeroIfNull(audit.getOldAbilityScore());
        original.uncertainty = audit.getOldAbilityUncertainty() == null ? BigDecimal.ONE : audit.getOldAbilityUncertainty();
        for (BigDecimal tier : PROFILE_TIERS) {
            AbilityScoringModels.ScoreOutput output = calculator.calculate(input(original, tier, factors));
            if (same(output.verifiedExperienceGain(), audit.getExperienceGain())) {
                return tier;
            }
        }
        return DEFAULT_PROFILE_CONFIDENCE;
    }

    /** A passed review unlocks the rank the score earned when it passed (same rule as the live review). */
    private void applyReviewsUntil(Deque<CapabilityPromotionReviewEntity> passed, Instant until, Cursor cursor) {
        while (!passed.isEmpty() && (until == null || !passed.peekFirst().getCompletedAt().isAfter(until))) {
            passed.pollFirst();
            String earned = rankPolicy.rankFor(cursor.ability);
            if (rankPolicy.index(earned) > rankPolicy.index(cursor.rank)) {
                cursor.rank = earned;
            }
        }
    }

    private boolean changed(CapabilityScoreAuditEntity audit,
                            CapabilityEvidenceLinkEntity link,
                            AbilityScoringModels.ScoreOutput output,
                            CapabilityEvidenceLinkStatus status) {
        return !same(audit.getOldExperienceScore(), output.oldExperienceScore())
                || !same(audit.getExperienceGain(), output.verifiedExperienceGain())
                || !same(audit.getNewExperienceScore(), output.newExperienceScore())
                || !same(audit.getOldAbilityScore(), output.oldAbilityScore())
                || !same(audit.getNewAbilityScore(), output.newAbilityScore())
                || !same(audit.getOldAbilityUncertainty(), output.oldAbilityUncertainty())
                || !same(audit.getNewAbilityUncertainty(), output.newAbilityUncertainty())
                || !status.name().equals(audit.getStatus())
                || link.getStatus() != status;
    }

    static boolean same(BigDecimal left, BigDecimal right) {
        return zeroIfNull(left).subtract(zeroIfNull(right)).abs().compareTo(TOLERANCE) < 0;
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private BigDecimal decimal(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(value.toString()).setScale(4, RoundingMode.HALF_UP);
        } catch (NumberFormatException exception) {
            return BigDecimal.ZERO;
        }
    }

    private AbilityEvidenceSourceType sourceType(Object value) {
        try {
            return AbilityEvidenceSourceType.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            return AbilityEvidenceSourceType.SELF_REPORT;
        }
    }

    private Map<String, Object> readMap(String json) {
        try {
            Map<String, Object> map = objectMapper.readValue(json == null || json.isBlank() ? "{}" : json, OBJECT_MAP);
            return map == null ? Map.of() : map;
        } catch (JsonProcessingException exception) {
            return Map.of();
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("回放审计 JSON 序列化失败", exception);
        }
    }

    private static final class Cursor {
        BigDecimal experience = BigDecimal.ZERO.setScale(4);
        BigDecimal ability = BigDecimal.ZERO.setScale(4);
        BigDecimal uncertainty = BigDecimal.ONE.setScale(4);
        String rank = "UNRATED";
        int count;
    }

    public record Step(
            CapabilityEvidenceLinkEntity link,
            CapabilityScoreAuditEntity audit,
            AbilityScoringModels.ScoreOutput output,
            CapabilityEvidenceLinkStatus status,
            BigDecimal profileConfidence,
            boolean changed
    ) {
    }

    public record Snapshot(BigDecimal experience, BigDecimal ability, BigDecimal uncertainty, String rank, int evidenceCount) {
        static final Snapshot EMPTY = new Snapshot(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, "UNRATED", 0);

        static Snapshot of(UserCapabilityStateEntity state) {
            return new Snapshot(
                    zeroIfNull(state.getExperienceScore()),
                    zeroIfNull(state.getAbilityScore()),
                    state.getAbilityUncertainty() == null ? BigDecimal.ONE : state.getAbilityUncertainty(),
                    state.getRankName() == null ? "UNRATED" : state.getRankName(),
                    state.getEvidenceCount());
        }

        /** Same numbers within rounding; used to tell whether a replay changes anything. */
        public boolean sameAs(Snapshot other) {
            return same(experience, other.experience) && same(ability, other.ability)
                    && same(uncertainty, other.uncertainty) && rank.equals(other.rank)
                    && evidenceCount == other.evidenceCount;
        }
    }

    public record Plan(
            String userId,
            Long bucketId,
            UserCapabilityStateEntity state,
            List<Step> steps,
            Snapshot before,
            Snapshot after
    ) {
        public long changedSteps() {
            return steps.stream().filter(Step::changed).count();
        }
    }
}
