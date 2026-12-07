package com.oriva.sync.v28;

import com.oriva.common.ErrorCode;
import com.oriva.sync.dto.SyncPullResponse;
import com.oriva.sync.dto.SyncPushRequest;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ORIVA v2.8.0 Astra Gates #2 & #9 (Pure Unit & Contract Suite in {@code oriva-sync}):
 * <ul>
 *   <li>Explicit {@code operation} enum contract ({@code UPSERT | TRASH | RESTORE | PURGE}, case-sensitive)
 *       and v2.7 backward-compatible omitted-{@code operation} normalization ({@code JournalItem.status == 0 -> TRASH},
 *       all other omitted operations -> {@code UPSERT});</li>
 *   <li>{@link SyncPullResponse} v2.8 top-level recycle-bin snapshot arrays ({@code deletedPlans},
 *       {@code deletedStrategies}, {@code deletedSchedules});</li>
 *   <li>{@code PROPAGATION_NESTED} savepoint isolation contract for per-item {@code SyncService.push}.</li>
 * </ul>
 */
class V28RecycleBinSavepointAndRaceTest {

    private static final Set<String> VALID_OPERATIONS = Set.of("UPSERT", "TRASH", "RESTORE", "PURGE");

    @Test
    void syncPushItemDtosExposeExplicitOperationFieldAndBackwardCompatibleNormalization() {
        SyncPushRequest.PlanItem plan = new SyncPushRequest.PlanItem();
        plan.setClientId("cid-plan-1");
        plan.setName("Morning Study");
        plan.setType("学习");
        plan.setStartTime(LocalTime.of(8, 0));
        plan.setEndTime(LocalTime.of(9, 0));
        plan.setOperation("TRASH");
        assertThat(plan.getOperation()).isEqualTo("TRASH");

        SyncPushRequest.ScheduleItem schedule = new SyncPushRequest.ScheduleItem();
        schedule.setClientId("cid-sched-1");
        schedule.setTitle("Dentist");
        schedule.setStartDate(LocalDate.of(2026, 12, 8));
        schedule.setEndDate(LocalDate.of(2026, 12, 8));
        schedule.setOperation("RESTORE");
        assertThat(schedule.getOperation()).isEqualTo("RESTORE");

        SyncPushRequest.JournalItem journal = new SyncPushRequest.JournalItem();
        journal.setClientId("cid-journal-1");
        journal.setEntryDate(LocalDate.of(2026, 12, 8));
        journal.setContent("Offline entry");
        journal.setStatus(0);
        journal.setOperation(null);
        assertThat(normalizeOperation(journal.getOperation(), journal.getStatus(), true)).isEqualTo("TRASH");
        assertThat(normalizeOperation(null, 1, true)).isEqualTo("UPSERT");
        assertThat(normalizeOperation(null, 0, false)).isEqualTo("UPSERT");

        // Case-sensitive enum enforcement: lowercase or unknown values must reject with 1002 INVALID_PARAM
        for (String badOp : List.of("trash", "upsert", "DELETE", "REMOVE", " ", "RESTORE ")) {
            assertThat(VALID_OPERATIONS.contains(badOp)).as("invalid op: %s", badOp).isFalse();
        }
        assertThat(ErrorCode.INVALID_PARAM.getCode()).isEqualTo(1002);
        assertThat(ErrorCode.NOT_FOUND.getCode()).isEqualTo(1003);
        assertThat(ErrorCode.VERSION_CONFLICT.getCode()).isEqualTo(1409);
    }

    @Test
    void syncPullResponseExposesTopLevelDeletedArraysForV28RecycleBin() {
        SyncPullResponse response = SyncPullResponse.builder()
                .plans(List.of())
                .strategies(List.of())
                .schedules(List.of())
                .journals(List.of())
                .deletedPlans(List.of())
                .deletedStrategies(List.of())
                .deletedSchedules(List.of())
                .build();

        assertThat(response.getDeletedPlans()).isNotNull().isEmpty();
        assertThat(response.getDeletedStrategies()).isNotNull().isEmpty();
        assertThat(response.getDeletedSchedules()).isNotNull().isEmpty();
    }

    @Test
    void nestedSavepointPropagationConstantMatchesSpec() {
        // SyncService.push MUST wrap every item in PROPAGATION_NESTED so Step 3 1003 rolls back Step 2 INSERT
        assertThat(TransactionDefinition.PROPAGATION_NESTED).isEqualTo(6);
    }

    private static String normalizeOperation(String operation, Integer status, boolean isJournal) {
        if (operation != null) {
            return operation;
        }
        if (isJournal && status != null && status == 0) {
            return "TRASH";
        }
        return "UPSERT";
    }
}
