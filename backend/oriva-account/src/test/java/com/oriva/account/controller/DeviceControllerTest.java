package com.oriva.account.controller;

import com.oriva.account.entity.Device;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.account.service.DeviceService;
import com.oriva.common.ErrorCode;
import com.oriva.common.GlobalExceptionHandler;
import com.oriva.common.auth.AuthInterceptor;
import com.oriva.common.auth.DeviceOwnershipVerifier;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.auth.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DeviceController MockMvc 集成单测：验证主设备权限门禁（1006 FORBIDDEN）与设备归属拦截（1001）。
 */
@ExtendWith(MockitoExtension.class)
class DeviceControllerTest {

    private static final String TEST_SECRET = "planlock-device-controller-test-secret-32b";

    @Mock
    private DeviceMapper deviceMapper;
    @Mock
    private UserMapper userMapper;
    @Mock
    private DeviceOwnershipVerifier ownershipVerifier;

    private JwtUtil jwtUtil;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        jwtUtil = new JwtUtil(TEST_SECRET, 60L);
        DeviceService deviceService = new DeviceService(deviceMapper, userMapper);
        mvc = MockMvcBuilders.standaloneSetup(new DeviceController(deviceService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(new AuthInterceptor(jwtUtil, null, ownershipVerifier))
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void nonPrimaryDeviceGets1006OnSetPrimaryAndUnbind() throws Exception {
        Device primary = device(1L, 10L, true);
        Device secondary = device(2L, 10L, false);
        when(ownershipVerifier.existsOwnedDevice(10L, 2L)).thenReturn(true);
        when(deviceMapper.findByUserIdForUpdate(10L)).thenReturn(List.of(primary, secondary));

        String secondaryToken = jwtUtil.generate(10L, 2L);

        mvc.perform(put("/api/v1/devices/2/primary").header("Authorization", "Bearer " + secondaryToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mvc.perform(delete("/api/v1/devices/1").header("Authorization", "Bearer " + secondaryToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mvc.perform(delete("/api/v1/devices/2").header("Authorization", "Bearer " + secondaryToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    void primaryDeviceSucceedsAndInactiveDeviceGets1001() throws Exception {
        Device primary = device(1L, 10L, true);
        Device secondary = device(2L, 10L, false);
        when(ownershipVerifier.existsOwnedDevice(10L, 1L)).thenReturn(true);
        when(deviceMapper.findByUserIdForUpdate(10L)).thenReturn(List.of(primary, secondary));
        when(deviceMapper.setPrimary(2L, 10L)).thenReturn(1);
        when(deviceMapper.deleteOwned(2L, 10L)).thenReturn(1);

        String primaryToken = jwtUtil.generate(10L, 1L);
        mvc.perform(put("/api/v1/devices/2/primary").header("Authorization", "Bearer " + primaryToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mvc.perform(delete("/api/v1/devices/2").header("Authorization", "Bearer " + primaryToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        String revokedToken = jwtUtil.generate(10L, 99L);
        mvc.perform(delete("/api/v1/devices/2").header("Authorization", "Bearer " + revokedToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));
    }

    @Test
    void deviceListRejectsSameTokenAfterOwnershipIsRemoved() throws Exception {
        when(ownershipVerifier.existsOwnedDevice(10L, 1L)).thenReturn(true, false);
        String token = jwtUtil.generate(10L, 1L);

        mvc.perform(get("/api/v1/devices").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        mvc.perform(get("/api/v1/devices").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));
    }

    private static Device device(Long id, Long userId, boolean primary) {
        Device d = new Device();
        d.setId(id);
        d.setUserId(userId);
        d.setIsPrimary(primary);
        d.setLastOnlineAt(LocalDateTime.now());
        return d;
    }
}
