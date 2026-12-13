package com.oriva.account.service;

import com.oriva.account.entity.Device;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.auth.AuthInterceptor;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.auth.UserContext;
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

    @Test
    void nonPrimaryActorCannotUnbindSelfOrPrimaryOrTransferPrimary() {
        Device primary = primaryDevice(1L, 10L);
        Device secondary = device(2L, 10L, LocalDateTime.now());
        when(deviceMapper.findByUserIdForUpdate(10L)).thenReturn(List.of(primary, secondary));

        assertForbidden(() -> deviceService.unbind(10L, 2L, 2L));
        assertForbidden(() -> deviceService.unbind(10L, 2L, 1L));
        assertForbidden(() -> deviceService.setPrimary(10L, 2L, 2L));

        verify(deviceMapper, never()).deleteOwned(any(), any());
        verify(deviceMapper, never()).clearPrimary(any());
        verify(deviceMapper, never()).setPrimary(any(), any());
    }

    @Test
    void primaryActorCanUnbindOtherDevicesAndTransferPrimary() {
        com.oriva.common.SseEventPublisher publisher = mock(com.oriva.common.SseEventPublisher.class);
        DeviceService serviceWithSse = new DeviceService(deviceMapper, userMapper, null, null, publisher);
        Device primary = primaryDevice(1L, 10L);
        Device secondary = device(2L, 10L, LocalDateTime.now());
        when(deviceMapper.findByUserIdForUpdate(10L)).thenReturn(List.of(primary, secondary));
        when(deviceMapper.deleteOwned(2L, 10L)).thenReturn(1);
        when(deviceMapper.setPrimary(2L, 10L)).thenReturn(1);

        serviceWithSse.unbind(10L, 1L, 2L);
        verify(deviceMapper).deleteOwned(2L, 10L);
        verify(publisher).publishDeviceRevoked(10L, 2L, "UNBOUND_BY_USER");

        assertForbidden(() -> serviceWithSse.unbind(10L, 1L, 1L));
        verify(deviceMapper, never()).deleteOwned(1L, 10L);
        verify(publisher, never()).publishDeviceRevoked(10L, 1L, "UNBOUND_BY_USER");

        serviceWithSse.setPrimary(10L, 1L, 2L);
        InOrder order = inOrder(userMapper, deviceMapper);
        order.verify(userMapper).findByIdForUpdate(10L);
        order.verify(deviceMapper).findByUserIdForUpdate(10L);
        order.verify(deviceMapper).clearPrimary(10L);
        order.verify(deviceMapper).setPrimary(2L, 10L);
    }

    @Test
    void solePrimaryDeviceCanUnbindItself() {
        when(deviceMapper.findByUserIdForUpdate(10L)).thenReturn(List.of(primaryDevice(1L, 10L)));
        when(deviceMapper.deleteOwned(1L, 10L)).thenReturn(1);

        deviceService.unbind(10L, 1L, 1L);
        verify(deviceMapper).deleteOwned(1L, 10L);
    }

    @Test
    void multipleDevicesWithoutPrimaryRequireAdminRecovery() {
        Device d1 = device(1L, 10L, LocalDateTime.now());
        Device d2 = device(2L, 10L, LocalDateTime.now());
        when(deviceMapper.findByUserIdForUpdate(10L)).thenReturn(List.of(d1, d2));

        assertForbidden(() -> deviceService.unbind(10L, 2L, 1L));
        assertForbidden(() -> deviceService.unbind(10L, 2L, 2L));
        assertForbidden(() -> deviceService.setPrimary(10L, 2L, 2L));
        verify(deviceMapper, never()).deleteOwned(any(), any());
        verify(deviceMapper, never()).setPrimary(any(), any());
    }

    @Test
    void soleLegacyDeviceCanSetItselfAsPrimary() {
        when(deviceMapper.findByUserIdForUpdate(10L)).thenReturn(List.of(device(1L, 10L, LocalDateTime.now())));
        when(deviceMapper.setPrimary(1L, 10L)).thenReturn(1);

        deviceService.setPrimary(10L, 1L, 1L);
        verify(deviceMapper).setPrimary(1L, 10L);
    }

    @Test
    void threeArgRejectsNullOrUnownedActorDevice() {
        assertForbidden(() -> deviceService.setPrimary(10L, null, 2L));
        assertForbidden(() -> deviceService.unbind(10L, null, 2L));

        when(deviceMapper.findByUserIdForUpdate(10L)).thenReturn(List.of(primaryDevice(1L, 10L)));
        assertThatThrownBy(() -> deviceService.unbind(10L, 99L, 1L))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.UNAUTHORIZED.getCode()));
    }

    private static Device primaryDevice(Long id, Long userId) {
        Device d = device(id, userId, LocalDateTime.now());
        d.setIsPrimary(true);
        return d;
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

    private static void assertForbidden(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.FORBIDDEN.getCode()));
    }
}
