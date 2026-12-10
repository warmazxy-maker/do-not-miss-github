package com.donotmiss.backend.capabilityv2;

import com.donotmiss.backend.achievement.AchievementRecordRepository;
import com.donotmiss.backend.mq.DomainEventPublisher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ReflectionCorrectionServiceTest {
    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");

    @Mock private ReflectionCorrectionRepository repository;
    @Mock private AchievementRecordRepository recordRepository;
    @Mock private CapabilityEvidenceInputService evidenceInputService;
    @Mock private CapabilityV2ScoringService scoringService;
    @Mock private DomainEventPublisher publisher;
    @Mock private PlatformTransactionManager transactionManager;

    private ReflectionCorrectionEntity row;

    private ReflectionCorrectionService service() {
        when(repository.findByRecordId(99L)).thenAnswer(invocation -> Optional.ofNullable(row));
        when(repository.findById(any())).thenAnswer(invocation -> Optional.ofNullable(row));
        when(repository.save(any())).thenAnswer(invocation -> {
            row = invocation.getArgument(0);
            return row;
        });
        when(repository.findTop50ByStatusInAndProcessAfterLessThanEqualOrderByProcessAfterAsc(any(), any()))
                .thenAnswer(invocation -> {
                    Instant at = invocation.getArgument(1);
                    java.util.Collection<?> statuses = invocation.getArgument(0);
                    return row != null && statuses.contains(row.getStatus()) && !row.getProcessAfter().isAfter(at)
                            ? List.of(row) : List.of();
                });
        return new ReflectionCorrectionService(repository, recordRepository, evidenceInputService, scoringService,
                publisher, null, null, transactionManager, 10, 3, "Asia/Tokyo", "off");
    }

    @Test
    void severalSavesWithinTheQuietPeriodBecomeOneCorrection() {
        ReflectionCorrectionService service = service();
        service.request(99L, "student-1");
        service.request(99L, "student-1");
        service.request(99L, "student-1");

        service.dispatchDue();
        verify(publisher, never()).publishAbilityEvidenceAssessment(anyLong(), anyString());
        assertTrue(row.getProcessAfter().isAfter(Instant.now().plus(Duration.ofMinutes(9))));

        row.setProcessAfter(Instant.now().minusSeconds(1));
        service.dispatchDue();
        verify(publisher, times(1)).publishAbilityEvidenceAssessment(99L, "student-1");
        assertEquals(ReflectionCorrectionEntity.Status.DISPATCHED, row.getStatus());
        assertEquals(1, row.getDayCount());
    }

    @Test
    void theFourthCorrectionOfTheDayWaitsForTomorrowInsteadOfBeingDropped() {
        ReflectionCorrectionService service = service();
        service.request(99L, "student-1");
        row.setDayKey(LocalDate.now(TOKYO));
        row.setDayCount(3);
        row.setProcessAfter(Instant.now().minusSeconds(1));

        service.dispatchDue();

        verify(publisher, never()).publishAbilityEvidenceAssessment(anyLong(), anyString());
        assertEquals(ReflectionCorrectionEntity.Status.WAITING, row.getStatus());
        assertEquals(LocalDate.now(TOKYO).plusDays(1).atStartOfDay(TOKYO).toInstant(), row.getProcessAfter());
    }

    @Test
    void aNewDayResetsTheCount() {
        ReflectionCorrectionService service = service();
        service.request(99L, "student-1");
        row.setDayKey(LocalDate.now(TOKYO).minusDays(1));
        row.setDayCount(3);
        row.setProcessAfter(Instant.now().minusSeconds(1));

        service.dispatchDue();

        verify(publisher).publishAbilityEvidenceAssessment(99L, "student-1");
        assertEquals(1, row.getDayCount());
    }

    @Test
    void waitingForAReviewDoesNotUseUpTheStudentsCorrections() {
        ReflectionCorrectionService service = service();
        service.request(99L, "student-1");
        row.setProcessAfter(Instant.now().minusSeconds(1));
        service.dispatchDue();

        service.recordOutcome(99L, ReflectionCorrectionService.Outcome.DEFERRED, "更正暂缓");

        assertEquals(ReflectionCorrectionEntity.Status.DEFERRED, row.getStatus());
        assertEquals(0, row.getDayCount());
        assertTrue(row.getProcessAfter().isAfter(Instant.now().plus(Duration.ofMinutes(50))));
    }

    @Test
    void anAnswerForAnOlderTextDoesNotCloseANewerEdit() {
        ReflectionCorrectionService service = service();
        service.request(99L, "student-1");
        row.setProcessAfter(Instant.now().minusSeconds(1));
        service.dispatchDue();
        service.request(99L, "student-1");

        service.recordOutcome(99L, ReflectionCorrectionService.Outcome.CORRECTED, "done");

        assertEquals(ReflectionCorrectionEntity.Status.WAITING, row.getStatus());
    }

    @Test
    void onlyARealChangeCounts() {
        assertFalse(ReflectionCorrectionService.reflectionChanged("做了接口", null, " 做了接口 ", ""));
        assertTrue(ReflectionCorrectionService.reflectionChanged("做了接口", null, "做了接口和部署", null));
        assertTrue(ReflectionCorrectionService.reflectionChanged(null, null, null, "学到了"));
    }
}
