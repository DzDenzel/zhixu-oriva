package com.oriva.plan;

import com.oriva.common.ErrorCode;
import com.oriva.common.GlobalExceptionHandler;
import com.oriva.common.auth.AuthInterceptor;
import com.oriva.common.auth.JwtUtil;
import com.oriva.plan.controller.PlanController;
import com.oriva.plan.service.PlanService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PlanControllerDeviceOwnershipTest {
    @Test
    void listAndDeleteRejectRevokedDevice() throws Exception {
        var jwt = new JwtUtil("planlock-plan-controller-test-secret-32b", 60L);
        var planService = mock(PlanService.class);
        var ownsDevice = new AtomicBoolean(true);
        var interceptor = new AuthInterceptor(jwt, null,
                (uid, did) -> uid == 10L && did == 2L && ownsDevice.get());
        var mvc = MockMvcBuilders.standaloneSetup(new PlanController(planService))
                .addInterceptors(interceptor)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        String authorization = "Bearer " + jwt.generate(10L, 2L);

        mvc.perform(get("/api/v1/plans").header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        ownsDevice.set(false);
        mvc.perform(get("/api/v1/plans").header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));
        mvc.perform(delete("/api/v1/plans/7").header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        verify(planService).list(10L);
        verify(planService, never()).delete(10L, 7L, null);
    }
}
