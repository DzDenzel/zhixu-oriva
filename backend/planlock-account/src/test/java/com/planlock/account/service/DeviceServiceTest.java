package com.planlock.account.service;

import com.planlock.account.entity.Device;
import com.planlock.account.mapper.DeviceMapper;
import com.planlock.account.mapper.UserMapper;
import com.planlock.common.BusinessException;
import com.planlock.common.ErrorCode;
import com.planlock.common.auth.AuthInterceptor;
import com.planlock.common.auth.JwtUtil;
import com.planlock.common.auth.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * DeviceService 单元测试（覆盖在线窗口计算、主设备切换顺序与归属越权拦截）。
 */
@ExtendWith(MockitoExtension.class)
class DeviceServiceTest {

    @Mock
    private DeviceMapper deviceMapper;

    @Mock
    private UserMapper userMapper;

    private DeviceService deviceService;

    @BeforeEach
    void setUp() {
        deviceService = new DeviceService(deviceMapper, userMapper);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void listComputesOnlineStatusWithinFiveMinuteWindow() {
        Device onlineDevice = device(1L, 10L, LocalDateTime.now().minusMinutes(2));
        Device offlineDevice = device(2L, 10L, LocalDateTime.now().minusMinutes(8));
        Device neverOnlineDevice = device(3L, 10L, null);
        when(deviceMapper.findByUserId(10L)).thenReturn(List.of(onlineDevice, offlineDevice, neverOnlineDevice));

        List<Device> result = deviceService.list(10L);

        assertThat(result).hasSize(3);
        assertThat(result.get(0).getOnline()).isTrue();
        assertThat(result.get(1).getOnline()).isFalse();
        assertThat(result.get(2).getOnline()).isFalse();
    }

    @Test
    void setPrimaryClearsOldPrimaryBeforeSettingNewPrimary() {
        when(deviceMapper.findByIdForUpdate(2L)).thenReturn(device(2L, 10L, LocalDateTime.now()));
        when(deviceMapper.setPrimary(2L, 10L)).thenReturn(1);

        deviceService.setPrimary(10L, 2L);

        InOrder order = inOrder(userMapper, deviceMapper);
        order.verify(userMapper).findByIdForUpdate(10L);
        order.verify(deviceMapper).findByIdForUpdate(2L);
        order.verify(deviceMapper).clearPrimary(10L);
        order.verify(deviceMapper).setPrimary(2L, 10L);
    }

    @Test
    void setPrimaryRejectsMissingOrForeignDevice() {
        when(deviceMapper.findByIdForUpdate(99L)).thenReturn(null);
        assertNotFound(() -> deviceService.setPrimary(10L, 99L));

        when(deviceMapper.findByIdForUpdate(2L)).thenReturn(device(2L, 88L, LocalDateTime.now()));
        assertNotFound(() -> deviceService.setPrimary(10L, 2L));

        verify(deviceMapper, never()).clearPrimary(any());
        verify(deviceMapper, never()).setPrimary(any(), any());
    }

    @Test
    void unbindDeletesOwnedDeviceAndRejectsForeignDevice() {
        when(deviceMapper.findByIdForUpdate(3L)).thenReturn(device(3L, 10L, LocalDateTime.now()));
        when(deviceMapper.deleteOwned(3L, 10L)).thenReturn(1);
        deviceService.unbind(10L, 3L);
        verify(deviceMapper).deleteOwned(3L, 10L);

        when(deviceMapper.findByIdForUpdate(4L)).thenReturn(device(4L, 77L, LocalDateTime.now()));
        assertNotFound(() -> deviceService.unbind(10L, 4L));
        verify(deviceMapper, never()).deleteOwned(4L, 10L);
    }

    @Test
    void unbindEvictsHeartbeatThrottleCacheOnlyAfterOwnedDeletion() {
        ThrottledDeviceActivityRecorder recorder = mock(ThrottledDeviceActivityRecorder.class);
        DeviceService serviceWithRecorder = new DeviceService(deviceMapper, userMapper, recorder);

        when(deviceMapper.findByIdForUpdate(3L)).thenReturn(device(3L, 10L, LocalDateTime.now()));
        when(deviceMapper.deleteOwned(3L, 10L)).thenReturn(1);
        serviceWithRecorder.unbind(10L, 3L);
        verify(recorder).evict(10L, 3L);

        when(deviceMapper.findByIdForUpdate(4L)).thenReturn(device(4L, 77L, LocalDateTime.now()));
        assertNotFound(() -> serviceWithRecorder.unbind(10L, 4L));
        verify(recorder, never()).evict(10L, 4L);
        verify(recorder, never()).evict(77L, 4L);
    }

    @Test
    void authenticatedRequestRefreshesStaleDeviceSoListImmediatelyReportsOnline() {
        Device stale = device(5L, 10L, LocalDateTime.now().minusMinutes(12));
        AtomicReference<Device> stored = new AtomicReference<>(stale);

        when(deviceMapper.touch(eq(5L), eq(10L), any(LocalDateTime.class))).thenAnswer(inv -> {
            stored.get().setLastOnlineAt(inv.getArgument(2));
            return 1;
        });
        when(deviceMapper.findByUserId(10L)).thenAnswer(inv -> List.of(stored.get()));

        ThrottledDeviceActivityRecorder recorder = new ThrottledDeviceActivityRecorder(deviceMapper);
        JwtUtil jwtUtil = new JwtUtil("planlock-device-online-test-secret-32", 60);
        AuthInterceptor interceptor = new AuthInterceptor(jwtUtil, recorder);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + jwtUtil.generate(10L, 5L));
        interceptor.preHandle(request, new MockHttpServletResponse(), new Object());

        List<Device> result = deviceService.list(10L);
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().getOnline()).isTrue();
    }

    private static Device device(Long id, Long userId, LocalDateTime lastOnlineAt) {
        Device d = new Device();
        d.setId(id);
        d.setUserId(userId);
        d.setLastOnlineAt(lastOnlineAt);
        return d;
    }

    private static void assertNotFound(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.NOT_FOUND.getCode()));
    }
}
