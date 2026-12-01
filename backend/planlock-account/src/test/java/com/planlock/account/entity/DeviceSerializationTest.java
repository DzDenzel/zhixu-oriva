package com.planlock.account.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.planlock.account.controller.DeviceController;
import com.planlock.account.service.DeviceService;
import com.planlock.common.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Device 局部 ISO-8601 偏移序列化单测：覆盖东八区（+08:00）与 UTC（Z）输出，
 * 并验证全局 LocalDateTime 墙上时间序列化不受影响。
 */
class DeviceSerializationTest {

    private final ObjectMapper objectMapper = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final TimeZone originalTimeZone = TimeZone.getDefault();

    @AfterEach
    void restoreTimeZone() {
        TimeZone.setDefault(originalTimeZone);
    }

    @Test
    void serializesDeviceTimestampsWithAsiaShanghaiOffsetAndKeepsOtherWallTimesUnchanged() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        Device device = sampleDevice(LocalDateTime.of(2026, 12, 2, 0, 30, 0));

        JsonNode tree = objectMapper.readTree(objectMapper.writeValueAsString(device));
        assertThat(tree.path("lastOnlineAt").asText()).isEqualTo("2026-12-02T00:30:00+08:00");
        assertThat(tree.path("createdAt").asText()).isEqualTo("2026-12-01T10:00:00+08:00");
        assertThat(tree.path("updatedAt").asText()).isEqualTo("2026-12-02T00:30:00+08:00");

        MockMvc mvc = buildDeviceMvc(device);
        mvc.perform(get("/api/v1/devices"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].lastOnlineAt").value("2026-12-02T00:30:00+08:00"))
                .andExpect(jsonPath("$.data[0].createdAt").value("2026-12-01T10:00:00+08:00"))
                .andExpect(jsonPath("$.data[0].updatedAt").value("2026-12-02T00:30:00+08:00"));

        // 全局 LocalDateTime 序列化仍保持无偏移本地墙上时间
        record PlainWallClock(LocalDateTime startedAt) {}
        String plainJson = objectMapper.writeValueAsString(new PlainWallClock(LocalDateTime.of(2026, 12, 2, 0, 30, 0)));
        assertThat(plainJson).contains("\"2026-12-02T00:30:00\"").doesNotContain("+08:00").doesNotContain("Z");
    }

    @Test
    void serializesDeviceTimestampsWithUtcSuffixAndAllowsNullTimestamps() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Device device = sampleDevice(LocalDateTime.of(2026, 12, 2, 0, 30, 0));

        MockMvc mvc = buildDeviceMvc(device);
        mvc.perform(get("/api/v1/devices"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].lastOnlineAt").value("2026-12-02T00:30:00Z"))
                .andExpect(jsonPath("$.data[0].createdAt").value("2026-12-01T10:00:00Z"))
                .andExpect(jsonPath("$.data[0].updatedAt").value("2026-12-02T00:30:00Z"));

        device.setLastOnlineAt(null);
        JsonNode nullTree = objectMapper.readTree(objectMapper.writeValueAsString(device));
        assertThat(nullTree.path("lastOnlineAt").isNull()).isTrue();
    }

    private MockMvc buildDeviceMvc(Device device) {
        DeviceService deviceService = mock(DeviceService.class);
        when(deviceService.list(null)).thenReturn(List.of(device));
        return MockMvcBuilders.standaloneSetup(new DeviceController(deviceService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    private static Device sampleDevice(LocalDateTime onlineAt) {
        Device device = new Device();
        device.setId(7L);
        device.setUserId(42L);
        device.setDeviceName("Edge Web");
        device.setPlatform("web");
        device.setDeviceUid("web-uid-1");
        device.setIsPrimary(true);
        device.setLastOnlineAt(onlineAt);
        device.setCreatedAt(LocalDateTime.of(2026, 12, 1, 10, 0, 0));
        device.setUpdatedAt(onlineAt);
        device.setOnline(true);
        return device;
    }
}
