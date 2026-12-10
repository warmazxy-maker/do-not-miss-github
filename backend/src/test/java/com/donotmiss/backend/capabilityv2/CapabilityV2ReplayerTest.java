package com.donotmiss.backend.capabilityv2;

import com.donotmiss.backend.abilityscore.AbilityEvidenceSourceType;
import com.donotmiss.backend.abilityscore.AbilityScoreCalculator;
import com.donotmiss.backend.abilityscore.AbilityScoringModels;
import com.donotmiss.backend.abilityscore.JudgeDecision;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The replay is the heart of PROBLEM_LOG 079: it must reproduce an untouched history exactly,
 * and recompute everything after a piece of evidence that was replaced.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CapabilityV2ReplayerTest {
    private static final String USER = "student-1";
    private static final Long BUCKET = 7L;
    private static final Instant T0 = Instant.parse("2026-11-01T00:00:00Z");

    private final AbilityScoreCalculator calculator = new AbilityScoreCalculator();
    private final RankPromotionPolicy rankPolicy = new RankPromotionPolicy(calculator);
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock private UserCapabilityStateRepository stateRepository;
    @Mock private CapabilityEvidenceLinkRepository linkRepository;
    @Mock private CapabilityScoreAuditRepository auditRepository;
    @Mock private CapabilityPromotionReviewRepository reviewRepository;

    private final List<CapabilityEvidenceLinkEntity> links = new ArrayList<>();
    private final List<CapabilityScoreAuditEntity> audits = new ArrayList<>();
    private final List<CapabilityPromotionReviewEntity> reviews = new ArrayList<>();
    private final UserCapabilityStateEntity state = new UserCapabilityStateEntity();

    /** Live scoring, as CapabilityV2ScoringService does it: one evidence after another on the state row. */
    private void scoreLive(long linkId, String difficulty, String quality, String contribution, BigDecimal profileConfidence,
                           boolean storeProfileConfidence) {
        AbilityScoringModels.ScoreOutput output = calculator.calculate(new AbilityScoringModels.ScoreInput(
                state.getExperienceScore(), state.getAbilityScore(), state.getAbilityUncertainty(), state.getRankName(),
                profileConfidence, new BigDecimal(difficulty), new BigDecimal(quality), new BigDecimal(contribution),
                new BigDecimal("0.8000"), new BigDecimal("0.8500"), new BigDecimal("0.7000"), new BigDecimal("0.8000"),
                BigDecimal.ONE, AbilityEvidenceSourceType.ORGANIZATION_ACTIVITY_RECORD));
        CapabilityEvidenceLinkStatus status = rankPolicy.startsHold(
                state.getRankName(), output.oldAbilityScore(), output.newAbilityScore())
                ? CapabilityEvidenceLinkStatus.REVIEW_REQUIRED : CapabilityEvidenceLinkStatus.SCORED;
        state.setExperienceScore(output.newExperienceScore());
        state.setAbilityScore(output.newAbilityScore());
        state.setAbilityUncertainty(output.newAbilityUncertainty());
        state.setRankName(rankPolicy.nextAppliedRank(state.getRankName(), output.proposedRank()));
        state.setEvidenceCount(state.getEvidenceCount() + 1);

        CapabilityEvidenceLinkEntity link = new CapabilityEvidenceLinkEntity();
        set(link, "id", linkId);
        set(link, "createdAt", T0.plusSeconds(linkId * 3600));
        link.setUserId(USER);
        link.setBucketId(BUCKET);
        link.setStatus(status);
        links.add(link);

        Map<String, Object> factors = new LinkedHashMap<>(output.factorSnapshot());
        if (storeProfileConfidence) {
            factors.put("profileConfidence", profileConfidence);
        }
        CapabilityScoreAuditEntity audit = new CapabilityScoreAuditEntity();
        audit.setUserId(USER);
        audit.setBucketId(BUCKET);
        audit.setEvidenceLinkId(linkId);
        audit.setStatus(status.name());
        audit.setOldExperienceScore(output.oldExperienceScore());
        audit.setExperienceGain(output.verifiedExperienceGain());
        audit.setNewExperienceScore(output.newExperienceScore());
        audit.setOldAbilityScore(output.oldAbilityScore());
        audit.setNewAbilityScore(output.newAbilityScore());
        audit.setOldAbilityUncertainty(output.oldAbilityUncertainty());
        audit.setNewAbilityUncertainty(output.newAbilityUncertainty());
        audit.setFactorSnapshotJson(json(factors));
        audits.add(audit);
    }

    private CapabilityV2Replayer replayer() {
        when(stateRepository.findByUserIdAndBucketId(USER, BUCKET)).thenReturn(Optional.of(state));
        when(linkRepository.findByUserIdAndBucketIdOrderByCreatedAtAscIdAsc(USER, BUCKET)).thenReturn(links);
        when(auditRepository.findByUserIdAndBucketIdOrderByCreatedAtAscIdAsc(USER, BUCKET)).thenReturn(audits);
        when(reviewRepository.findByUserIdAndBucketIdOrderByCreatedAtAscIdAsc(USER, BUCKET)).thenReturn(reviews);
        return new CapabilityV2Replayer(calculator, rankPolicy, stateRepository, linkRepository, auditRepository,
                reviewRepository, objectMapper);
    }

    @Test
    void anUntouchedHistoryReplaysToExactlyTheStoredState() {
        scoreLive(1, "30", "0.80", "0.70", new BigDecimal("0.5000"), true);
        scoreLive(2, "45", "0.90", "0.85", new BigDecimal("0.5000"), true);
        scoreLive(3, "50", "0.70", "0.60", new BigDecimal("0.5000"), true);

        CapabilityV2Replayer.Plan plan = replayer().plan(USER, BUCKET);

        assertEquals(0, plan.changedSteps());
        assertTrue(plan.before().sameAs(plan.after()), plan.before() + " vs " + plan.after());
    }

    @Test
    void oldAuditsWithoutAStoredProfileConfidenceAreReproducedByTheirMultiplierTier() {
        // 0.75 falls in the 1.05 tier; the audit does not say so, the replay must find it.
        scoreLive(1, "30", "0.80", "0.70", new BigDecimal("0.7500"), false);
        scoreLive(2, "45", "0.90", "0.85", new BigDecimal("0.7500"), false);

        CapabilityV2Replayer.Plan plan = replayer().plan(USER, BUCKET);

        assertEquals(0, plan.changedSteps());
        assertTrue(plan.before().sameAs(plan.after()));
    }

    @Test
    void replacingTheFirstEvidenceRecomputesEverythingAfterIt() {
        scoreLive(1, "60", "0.95", "0.95", new BigDecimal("0.5000"), true);
        scoreLive(2, "45", "0.90", "0.85", new BigDecimal("0.5000"), true);
        scoreLive(3, "50", "0.70", "0.60", new BigDecimal("0.5000"), true);
        CapabilityV2Replayer.Snapshot stored = CapabilityV2Replayer.Snapshot.of(state);
        BigDecimal thirdStartBefore = audits.get(2).getOldAbilityScore();
        links.getFirst().setStatus(CapabilityEvidenceLinkStatus.SUPERSEDED);

        CapabilityV2Replayer replayer = replayer();
        CapabilityV2Replayer.Plan plan = replayer.apply(replayer.plan(USER, BUCKET), 900L);

        // Expected: the same two remaining pieces of evidence scored live on an empty bucket.
        UserCapabilityStateEntity expected = new UserCapabilityStateEntity();
        CapabilityV2ReplayerTest fresh = new CapabilityV2ReplayerTest();
        fresh.scoreLive(2, "45", "0.90", "0.85", new BigDecimal("0.5000"), true);
        fresh.scoreLive(3, "50", "0.70", "0.60", new BigDecimal("0.5000"), true);
        CapabilityV2Replayer.Snapshot wanted = CapabilityV2Replayer.Snapshot.of(fresh.state);

        assertEquals(2, plan.changedSteps(), "both later pieces of evidence start from a different score now");
        assertTrue(plan.after().sameAs(wanted), plan.after() + " vs " + wanted);
        assertTrue(plan.after().ability().compareTo(stored.ability()) < 0);
        assertEquals(2, state.getEvidenceCount());
        assertFalse(CapabilityV2Replayer.same(thirdStartBefore, audits.get(2).getOldAbilityScore()),
                "the third evidence now starts from a lower score");
        assertTrue(audits.get(2).getFactorSnapshotJson().contains("\"replays\""), "the old numbers are kept in the audit");
        assertTrue(audits.get(2).getFactorSnapshotJson().contains("900"));
        verify(auditRepository, never()).save(audits.getFirst());
    }

    @Test
    void aCorrectionMayLowerTheRankButLiveScoringNeverDoes() {
        long id = 1;
        while (rankPolicy.index(state.getRankName()) == 0 && id < 40) {
            scoreLive(id++, "70", "0.95", "0.95", new BigDecimal("0.9000"), true);
        }
        String rankBefore = state.getRankName();
        links.forEach(link -> link.setStatus(CapabilityEvidenceLinkStatus.SUPERSEDED));

        CapabilityV2Replayer replayer = replayer();
        CapabilityV2Replayer.Plan plan = replayer.apply(replayer.plan(USER, BUCKET), 1L);

        assertTrue(rankPolicy.index(rankBefore) > 0, "setup: the bucket had a rank");
        assertEquals("UNRATED", plan.after().rank());
        assertEquals(0, state.getEvidenceCount(), "an emptied bucket is hidden from the profile");
        assertEquals(0, state.getAbilityScore().signum());
    }

    @Test
    void aPassedReviewUnlocksTheRankTheReplayedScoreEarnsAtThatTime() {
        // Climb until a gated promotion is held.
        long id = 1;
        while (!rankPolicy.promotionPending(state.getRankName(), state.getAbilityScore()) && id < 40) {
            scoreLive(id++, "80", "0.95", "0.95", new BigDecimal("0.9000"), true);
        }
        assertTrue(rankPolicy.promotionPending(state.getRankName(), state.getAbilityScore()), "setup: a hold is open");
        CapabilityPromotionReviewEntity review = new CapabilityPromotionReviewEntity();
        review.setDecision(JudgeDecision.PASS);
        review.setAppliedRank(rankPolicy.rankFor(state.getAbilityScore()));
        review.setCompletedAt(T0.plusSeconds(id * 3600 - 1800));
        reviews.add(review);
        state.setRankName(rankPolicy.rankFor(state.getAbilityScore()));
        scoreLive(id, "80", "0.95", "0.95", new BigDecimal("0.9000"), true);

        CapabilityV2Replayer.Plan plan = replayer().plan(USER, BUCKET);

        assertEquals(0, plan.changedSteps());
        assertEquals(state.getRankName(), plan.after().rank());
    }

    @Test
    void anOpenReviewIsReported() {
        when(reviewRepository.findByOpenKey(CapabilityPromotionReviewEntity.openKeyFor(USER, BUCKET)))
                .thenReturn(Optional.of(new CapabilityPromotionReviewEntity()));
        CapabilityV2Replayer replayer = new CapabilityV2Replayer(calculator, rankPolicy, stateRepository, linkRepository,
                auditRepository, reviewRepository, objectMapper);

        assertTrue(replayer.reviewOpen(USER, BUCKET));
        assertFalse(replayer.reviewOpen(USER, 8L));
        verify(stateRepository, never()).save(any());
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void set(Object target, String field, Object value) {
        try {
            var declared = target.getClass().getDeclaredField(field);
            declared.setAccessible(true);
            declared.set(target, value);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
