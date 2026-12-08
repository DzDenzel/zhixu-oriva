package com.oriva.record.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.record.dto.ExecutionRecordRequest;
import com.oriva.record.dto.PlanExecutionStat;
import com.oriva.record.dto.StatsResponse;
import com.oriva.record.dto.TodaySummary;
import com.oriva.record.dto.UnlockRecordRequest;
import com.oriva.record.dto.ViolationAppStat;
import com.oriva.record.dto.ViolationRecordRequest;
import com.oriva.record.entity.UnlockRecord;
import com.oriva.record.entity.ExecutionRecord;
import com.oriva.record.entity.ViolationRecord;
import com.oriva.record.mapper.ExecutionRecordMapper;
import com.oriva.record.mapper.RecordPlanRefMapper;
import com.oriva.record.mapper.UnlockRecordMapper;
import com.oriva.record.mapper.ViolationRecordMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecordServiceStatsTest {

    private ExecutionRecordMapper executions;
    private ViolationRecordMapper violations;
    private UnlockRecordMapper unlocks;
    private RecordPlanRefMapper planRefs;
    private RecordService service;

    @BeforeEach
    void setUp() {
        executions = mock(ExecutionRecordMapper.class);
        violations = mock(ViolationRecordMapper.class);
        unlocks = mock(UnlockRecordMapper.class);
        planRefs = mock(RecordPlanRefMapper.class);
        service = new RecordService(
                executions,
                violations,
                unlocks,
                planRefs,
                new ObjectMapper().findAndRegisterModules());
    }

    @Test
    void dayReportKeepsLegacyRowsOutAndReturnsDurationRankAndPlanStates() {
        LocalDate today = LocalDate.now();
        LocalDateTime start = today.atStartOfDay();
        LocalDateTime end = today.plusDays(1).atStartOfDay();

        List<ViolationAppStat> ranking = List.of(
                new ViolationAppStat("app.thirty", "三十", 2, 1_800_000L, 600_000L),
                new ViolationAppStat("app.twenty", "二十", 1, 1_200_000L, 0L),
                new ViolationAppStat("app.ten", "十", 1, 600_000L, 0L));
        List<PlanExecutionStat> planStats = List.of(
                new PlanExecutionStat(7L, 1, 1, 2_400_000L));
        UnlockRecord ending = new UnlockRecord();
        ending.setPlanId(7L);
        ending.setUnlockAt(start.plusHours(9));
        ending.setMethod("backup_password");

        when(executions.findCompletedBetween(9L, today, today)).thenReturn(List.of());
        when(executions.aggregateByPlanBetween(9L, today, today)).thenReturn(planStats);
        when(violations.aggregateClosedV2ByAppBetween(9L, start, end)).thenReturn(ranking);
        when(violations.countClosedV2Between(9L, start, end)).thenReturn(4);
        when(violations.sumClosedV2DurationBetween(9L, start, end)).thenReturn(3_600_000L);
        when(violations.countLegacyBetween(9L, start, end)).thenReturn(3);
        when(unlocks.findByUserBetween(9L, start, end)).thenReturn(List.of(ending));

        StatsResponse result = service.stats(9L, "day");

        assertEquals("day", result.getPeriod());
        assertEquals(4, result.getViolationCount());
        assertEquals(3_600_000L, result.getViolationDurationMs());
        assertEquals(List.of("app.thirty", "app.twenty", "app.ten"),
                result.getViolationByApp().stream().map(ViolationAppStat::getPackageName).toList());
        assertEquals(600_000L, result.getViolationByApp().getFirst().getApproxDurationMs());
        assertEquals(1, result.getPlanExecution().getFirst().getCompletedCount());
        assertEquals(1, result.getPlanExecution().getFirst().getEarlyEndedCount());
        assertEquals(2_400_000L, result.getPlanExecution().getFirst().getActualDurationMs());
        assertEquals(3, result.getLegacyViolationCount());
        assertEquals("backup_password", result.getEarlyEndings().getFirst().getMethod());
    }

    @Test
    void unknownPeriodFallsBackToWeekInsteadOfCreatingAnUnboundedRange() {
        when(executions.findCompletedBetween(eq(1L), any(), any())).thenReturn(List.of());
        when(executions.aggregateByPlanBetween(eq(1L), any(), any())).thenReturn(List.of());
        when(violations.aggregateClosedV2ByAppBetween(eq(1L), any(), any())).thenReturn(List.of());
        when(violations.countClosedV2Between(eq(1L), any(), any())).thenReturn(0);
        when(violations.sumClosedV2DurationBetween(eq(1L), any(), any())).thenReturn(0L);
        when(violations.countLegacyBetween(eq(1L), any(), any())).thenReturn(0);
        when(unlocks.findByUserBetween(eq(1L), any(), any())).thenReturn(List.of());

        assertEquals("week", service.stats(1L, "forever").getPeriod());
    }

    @Test
    void exportCarriesV2IntervalsInCsvAndJson() {
        LocalDateTime start = LocalDateTime.of(2026, 10, 4, 9, 0);
        LocalDateTime end = start.plusMinutes(30);
        ExecutionRecord execution = new ExecutionRecord();
        execution.setPlanId(7L);
        execution.setDeviceId(3L);
        execution.setPlanDate(start.toLocalDate());
        execution.setStatus(1);
        execution.setStartedAt(start);
        execution.setEndedAt(end);
        execution.setClientId("execution-1");
        ViolationRecord violation = new ViolationRecord();
        violation.setPlanId(7L);
        violation.setDeviceId(3L);
        violation.setRecordAt(start.plusMinutes(2));
        violation.setAppName("浏览器, \"安全\"\n版");
        violation.setPackageName("app.browser");
        violation.setStartedAt(start.plusMinutes(2));
        violation.setEndedAt(start.plusMinutes(12));
        violation.setDurationMs(600_000L);
        violation.setSourceLevel("USAGE_STATS_APPROXIMATE");
        violation.setClientId("violation-1");
        when(executions.findAllByUser(9L)).thenReturn(List.of(execution));
        when(violations.findAllByUser(9L)).thenReturn(List.of(violation));
        when(unlocks.findAllByUser(9L)).thenReturn(List.of());

        String csv = service.export(9L, "csv");
        String json = service.export(9L, "json");

        assertTrue(csv.startsWith("type,plan_id,device_id,at,status,app_name,package_name,method,client_id,started_at,ended_at,duration_ms,source_level\n"));
        assertTrue(csv.contains("execution,7,3,2026-10-04,1,,,,execution-1,2026-10-04T09:00,2026-10-04T09:30,,"), csv);
        assertTrue(csv.contains("violation,7,3,2026-10-04T09:02,,\"浏览器, \"\"安全\"\"\n版\",app.browser,,violation-1,2026-10-04T09:02,2026-10-04T09:12,600000,USAGE_STATS_APPROXIMATE"), csv);
        assertTrue(json.contains("\"durationMs\":600000"));
    }

    @Test
    void exportNeutralizesCsvFormulaTriggersBeforeQuoting() {
        LocalDateTime at = LocalDateTime.of(2026, 10, 5, 10, 0);
        String[] payloads = {
                "=CMD|' /C calc'!A0",
                "+SUM(1,2)",
                "-1+1",
                "@SUM(1,1)",
                "\t=1+1",
                "\r+1+1",
                "  =HYPERLINK(\"https://example.com\",\"click\"),x\ny",
                "\uFF1D1+1",
                "\uFF0B2",
                "\uFF0D3",
                "\uFF20cmd",
                "\u2007=1+1",
                "\u202F@SUM(1,1)",
                "\uFEFF+2"
        };
        List<ViolationRecord> list = new java.util.ArrayList<>();
        for (int i = 0; i < payloads.length; i++) {
            ViolationRecord v = new ViolationRecord();
            v.setPlanId(1L);
            v.setDeviceId(2L);
            v.setRecordAt(at.plusMinutes(i));
            v.setAppName(payloads[i]);
            v.setPackageName("app.formula." + i);
            v.setClientId("formula-" + i);
            list.add(v);
        }
        when(executions.findAllByUser(11L)).thenReturn(List.of());
        when(violations.findAllByUser(11L)).thenReturn(list);
        when(unlocks.findAllByUser(11L)).thenReturn(List.of());

        String csv = service.export(11L, "csv");

        assertTrue(csv.contains(",'=CMD|' /C calc'!A0,app.formula.0,"), csv);
        assertTrue(csv.contains(",\"'+SUM(1,2)\",app.formula.1,"), csv);
        assertTrue(csv.contains(",'-1+1,app.formula.2,"), csv);
        assertTrue(csv.contains(",\"'@SUM(1,1)\",app.formula.3,"), csv);
        assertTrue(csv.contains(",'\t=1+1,app.formula.4,"), csv);
        assertTrue(csv.contains(",\"'\r+1+1\",app.formula.5,"), csv);
        assertTrue(csv.contains(",\"'  =HYPERLINK(\"\"https://example.com\"\",\"\"click\"\"),x\ny\",app.formula.6,"), csv);
        assertTrue(csv.contains(",'\uFF1D1+1,app.formula.7,"), csv);
        assertTrue(csv.contains(",'\uFF0B2,app.formula.8,"), csv);
        assertTrue(csv.contains(",'\uFF0D3,app.formula.9,"), csv);
        assertTrue(csv.contains(",'\uFF20cmd,app.formula.10,"), csv);
        assertTrue(csv.contains(",'\u2007=1+1,app.formula.11,"), csv);
        assertTrue(csv.contains(",\"'\u202F@SUM(1,1)\",app.formula.12,"), csv);
        assertTrue(csv.contains(",'\uFEFF+2,app.formula.13,"), csv);
    }

    @Test
    void todayUsesRequestedZoneDateWindowAndExcludesOwnPackages() {
        ZoneId zone = ZoneId.of("America/New_York");
        LocalDate zoneToday = LocalDate.now(zone);
        LocalDateTime start = zoneToday.atStartOfDay();
        LocalDateTime end = zoneToday.plusDays(1).atStartOfDay();

        ViolationRecord thirdParty = new ViolationRecord();
        thirdParty.setPackageName("com.tencent.mm");
        ViolationRecord legacyNull = new ViolationRecord();
        legacyNull.setPackageName(null);
        ViolationRecord qaVariant = new ViolationRecord();
        qaVariant.setPackageName("com.oriva.app.qa");
        ViolationRecord req044Qa = new ViolationRecord();
        req044Qa.setPackageName(" COM.PLANLOCK.REQ044.QA ");
        ViolationRecord mainOwn = new ViolationRecord();
        mainOwn.setPackageName("com.oriva.app");

        when(executions.findByUserAndDate(15L, zoneToday)).thenReturn(List.of());
        when(violations.findByUserBetween(15L, start, end))
                .thenReturn(List.of(thirdParty, legacyNull, qaVariant, req044Qa, mainOwn));
        when(unlocks.findByUserBetween(15L, start, end)).thenReturn(List.of());

        TodaySummary summary = service.today(15L, zone);

        assertEquals(zoneToday, summary.getDate());
        assertEquals(2, summary.getViolationCount());
        assertEquals(0, summary.getUnlockCount());
        verify(violations).findByUserBetween(15L, start, end);
        verify(unlocks).findByUserBetween(15L, start, end);
    }

    @Test
    void betweenQueriesUseHalfOpenIntervalExcludingNextMidnight() throws Exception {
        String violationSql = String.join(" ",
                ViolationRecordMapper.class
                        .getMethod("findByUserBetween", Long.class, LocalDateTime.class, LocalDateTime.class)
                        .getAnnotation(org.apache.ibatis.annotations.Select.class)
                        .value());
        String unlockSql = String.join(" ",
                UnlockRecordMapper.class
                        .getMethod("findByUserBetween", Long.class, LocalDateTime.class, LocalDateTime.class)
                        .getAnnotation(org.apache.ibatis.annotations.Select.class)
                        .value());

        assertTrue(violationSql.contains("v.record_at >= #{start} AND v.record_at < #{end}"), violationSql);
        assertFalse(violationSql.contains("BETWEEN"), violationSql);
        assertTrue(unlockSql.contains("u.unlock_at >= #{start} AND u.unlock_at < #{end}"), unlockSql);
        assertFalse(unlockSql.contains("BETWEEN"), unlockSql);
    }

    @Test
    void historyWritesExcludeTrashedPlansAndRejectWithNotFound1003() throws Exception {
        String countSql = String.join(" ",
                RecordPlanRefMapper.class
                        .getMethod("countOwnedPlan", Long.class, Long.class)
                        .getAnnotation(org.apache.ibatis.annotations.Select.class)
                        .value());
        assertTrue(countSql.contains("deleted_at IS NULL"), countSql);

        when(planRefs.lockOwner(15L)).thenReturn(15L);
        when(planRefs.countOwnedPlan(99L, 15L)).thenReturn(0);

        ExecutionRecordRequest execReq = new ExecutionRecordRequest();
        execReq.setPlanId(99L);
        execReq.setPlanDate(LocalDate.of(2026, 12, 8));
        execReq.setStatus(1);
        execReq.setClientId("exec-trashed-1");
        BusinessException ex1 = assertThrows(BusinessException.class,
                () -> service.reportExecution(15L, 1L, execReq));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex1.getCode());
        verify(executions, never()).insert(any());

        ViolationRecordRequest violReq = new ViolationRecordRequest();
        violReq.setPlanId(99L);
        violReq.setRecordAt(LocalDateTime.of(2026, 12, 8, 9, 5));
        violReq.setAppName("Browser");
        violReq.setPackageName("com.example.browser");
        violReq.setClientId("viol-trashed-1");
        BusinessException ex2 = assertThrows(BusinessException.class,
                () -> service.reportViolation(15L, 1L, violReq));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex2.getCode());
        verify(violations, never()).insert(any());

        UnlockRecordRequest unlockReq = new UnlockRecordRequest();
        unlockReq.setPlanId(99L);
        unlockReq.setUnlockAt(LocalDateTime.of(2026, 12, 8, 9, 10));
        unlockReq.setMethod("backup_password");
        unlockReq.setClientId("unlock-trashed-1");
        BusinessException ex3 = assertThrows(BusinessException.class,
                () -> service.reportUnlock(15L, 1L, unlockReq));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex3.getCode());
        verify(unlocks, never()).insert(any());
    }
}
