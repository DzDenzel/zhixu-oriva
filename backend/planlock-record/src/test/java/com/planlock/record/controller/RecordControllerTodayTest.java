package com.planlock.record.controller;

import com.planlock.common.ErrorCode;
import com.planlock.common.GlobalExceptionHandler;
import com.planlock.common.auth.UserContext;
import com.planlock.record.dto.TodaySummary;
import com.planlock.record.service.RecordService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * RecordController /today tz 参数校验与透传 MockMvc 单测。
 */
class RecordControllerTodayTest {

    private RecordService recordService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        recordService = mock(RecordService.class);
        mvc = MockMvcBuilders.standaloneSetup(new RecordController(recordService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContext.set(42L, 7L);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void missingOrBlankTimezoneFallsBackToSystemDefault() throws Exception {
        TodaySummary summary = TodaySummary.builder()
                .date(LocalDate.of(2026, 12, 2))
                .executions(List.of())
                .violationCount(2)
                .unlockCount(1)
                .build();
        when(recordService.today(42L, ZoneId.systemDefault())).thenReturn(summary);

        mvc.perform(get("/api/v1/records/today"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.violationCount").value(2));

        mvc.perform(get("/api/v1/records/today").param("tz", "   "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.unlockCount").value(1));

        verify(recordService, times(2)).today(42L, ZoneId.systemDefault());
        verifyNoMoreInteractions(recordService);
    }

    @Test
    void validTimezoneIsForwarded() throws Exception {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        TodaySummary summary = TodaySummary.builder()
                .date(LocalDate.of(2026, 12, 2))
                .executions(List.of())
                .violationCount(1)
                .unlockCount(0)
                .build();
        when(recordService.today(eq(42L), eq(shanghai))).thenReturn(summary);

        mvc.perform(get("/api/v1/records/today").param("tz", " Asia/Shanghai "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.violationCount").value(1));

        verify(recordService).today(42L, shanghai);
        verifyNoMoreInteractions(recordService);
    }

    @Test
    void invalidAndOverlongPaddedTimezoneReturn1002WithoutCallingService() throws Exception {
        mvc.perform(get("/api/v1/records/today").param("tz", "Not/A_Zone"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()))
                .andExpect(jsonPath("$.message").value("无效时区参数"));

        // 超过 64 字符的填充值（即便 trim 后为合法 UTC）也必须在 trim 前被拒绝
        String paddedOver64 = " ".repeat(62) + "UTC";
        mvc.perform(get("/api/v1/records/today").param("tz", paddedOver64))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()))
                .andExpect(jsonPath("$.message").value("无效时区参数"));

        String blankOver64 = " ".repeat(65);
        mvc.perform(get("/api/v1/records/today").param("tz", blankOver64))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()))
                .andExpect(jsonPath("$.message").value("无效时区参数"));

        verifyNoInteractions(recordService);
    }
}
