package com.oriva.account.service;

import com.oriva.account.dto.AuthResponse;
import com.oriva.account.dto.BackupPasswordResetRequest;
import com.oriva.account.dto.BackupPasswordSetRequest;
import com.oriva.account.dto.DeviceRegisterRequest;
import com.oriva.account.dto.LoginRequest;
import com.oriva.account.dto.MeResponse;
import com.oriva.account.dto.RegisterRequest;
import com.oriva.account.dto.SendCodeRequest;
import com.oriva.account.entity.Device;
import com.oriva.account.entity.User;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.MergeMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.DeploymentMetadataProvider;
import com.oriva.common.ErrorCode;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.auth.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AuthService 单元测试（纯 JVM + Mockito，覆盖游客注册、登录、限流、合并鉴权与备用密码路径）。
 */
@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserMapper userMapper;

    @Mock
    private DeviceMapper deviceMapper;

    @Mock
    private MergeMapper mergeMapper;

    @Mock
    private VerificationCodeService verificationCodeService;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private DeploymentAuthLimiter deploymentAuthLimiter;

    private JwtUtil jwtUtil;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        jwtUtil = new JwtUtil("planlock-test-secret-key-0123456789", 60);
        authService = new AuthService(
                userMapper,
                deviceMapper,
                mergeMapper,
                verificationCodeService,
                passwordEncoder,
                jwtUtil,
                deploymentAuthLimiter
        );
        ReflectionTestUtils.setField(authService, "deploymentEnabled", false);
        UserContext.clear();
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void deviceRegisterCreatesAnonymousUserAndDeviceWhenUidIsNew() {
        DeviceRegisterRequest req = deviceReq("uid-new", "Pixel", "android");
        when(deviceMapper.findByDeviceUid("uid-new")).thenReturn(null);
        doAnswer(inv -> {
            ((User) inv.getArgument(0)).setId(101L);
            return 1;
        }).when(userMapper).insert(any(User.class));
        doAnswer(inv -> {
            ((Device) inv.getArgument(0)).setId(201L);
            return 1;
        }).when(deviceMapper).insert(any(Device.class));

        AuthResponse res = authService.deviceRegister(req);

        assertThat(res.getUserId()).isEqualTo(101L);
        assertThat(res.getDeviceId()).isEqualTo(201L);
        assertThat(res.getGuestUserId()).isNull();
        assertThat(jwtUtil.getUserId(res.getToken())).isEqualTo(101L);
        assertThat(jwtUtil.getDeviceId(res.getToken())).isEqualTo(201L);
    }

    @Test
    void deviceRegisterTouchesExistingAnonymousOwnerWithoutCreatingNewUser() {
        Device existing = device(202L, 102L, "uid-anon");
        User anonymous = new User();
        anonymous.setId(102L);
        when(deviceMapper.findByDeviceUid("uid-anon")).thenReturn(existing);
        when(deviceMapper.findByIdForUpdate(202L)).thenReturn(existing);
        when(userMapper.findByIdForUpdate(102L)).thenReturn(anonymous);
        when(deviceMapper.touch(eq(202L), eq(102L), any(LocalDateTime.class))).thenReturn(1);
        when(deviceMapper.updateDeviceName(eq(202L), eq(102L), any())).thenReturn(1);

        AuthResponse res = authService.deviceRegister(deviceReq("uid-anon", "Pixel", "android"));

        verify(deviceMapper).touch(eq(202L), eq(102L), any(LocalDateTime.class));
        verify(userMapper, never()).insert(any());
        assertThat(res.getUserId()).isEqualTo(102L);
        assertThat(res.getDeviceId()).isEqualTo(202L);
    }

    @Test
    void deviceRegisterDoesNotIssueRegisteredAccountTokenWhenDeviceUidReused() {
        Device existing = device(203L, 50L, "uid-reinstall");
        User registeredOwner = new User();
        registeredOwner.setId(50L);
        registeredOwner.setPhone("13800138000");

        when(deviceMapper.findByDeviceUid("uid-reinstall")).thenReturn(existing);
        when(deviceMapper.findByIdForUpdate(203L)).thenReturn(existing);
        when(userMapper.findByIdForUpdate(50L)).thenReturn(registeredOwner);
        doAnswer(inv -> {
            ((User) inv.getArgument(0)).setId(103L);
            return 1;
        }).when(userMapper).insert(any(User.class));
        doAnswer(inv -> {
            ((Device) inv.getArgument(0)).setId(303L);
            return 1;
        }).when(deviceMapper).insert(any(Device.class));

        AuthResponse res = authService.deviceRegister(deviceReq("uid-reinstall", "Phone", "android"));

        assertThat(res.getUserId()).isEqualTo(103L);
        assertThat(res.getDeviceId()).isEqualTo(303L);
        verify(deviceMapper, never()).updateOwned(any());
        verify(deviceMapper, never()).transferOwned(any(), any());
        assertThat(existing.getUserId()).isEqualTo(50L);

        ArgumentCaptor<Device> inserted = ArgumentCaptor.forClass(Device.class);
        verify(deviceMapper).insert(inserted.capture());
        assertThat(inserted.getValue().getUserId()).isEqualTo(103L);
        assertThat(inserted.getValue().getDeviceUid()).startsWith("anon-").isNotEqualTo("uid-reinstall");
    }

    @Test
    void deviceRegisterInDeploymentModeRequiresMatchingAuthenticatedBearerToken() {
        ReflectionTestUtils.setField(authService, "deploymentEnabled", true);
        DeviceRegisterRequest req = deviceReq("uid-dep", "Phone", "android");

        assertBusinessError(() -> authService.deviceRegister(req), ErrorCode.UNAUTHORIZED);

        String validToken = jwtUtil.generate(7L, 88L);
        MockHttpServletRequest httpReq = new MockHttpServletRequest();
        httpReq.addHeader("Authorization", "Bearer " + validToken);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(httpReq));

        Device bound = device(88L, 7L, "uid-dep");
        when(deviceMapper.findByIdForUpdate(88L)).thenReturn(bound);
        when(deviceMapper.touch(eq(88L), eq(7L), any(LocalDateTime.class))).thenReturn(1);
        when(deviceMapper.updateDeviceName(eq(88L), eq(7L), any())).thenReturn(1);

        AuthResponse res = authService.deviceRegister(req);

        verify(deviceMapper).touch(eq(88L), eq(7L), any(LocalDateTime.class));
        assertThat(res.getUserId()).isEqualTo(7L);
        assertThat(res.getDeviceId()).isEqualTo(88L);
    }

    @Test
    void registerSucceedsAndCapturesPreviousGuestUserId() {
        RegisterRequest req = new RegisterRequest();
        req.setAccount("user@example.com");
        req.setCode("123456");
        req.setPassword("secret123");
        req.setDeviceUid("uid-guest");
        req.setDeviceName("MyPhone");
        req.setPlatform("android");

        when(verificationCodeService.verify("user@example.com", "123456")).thenReturn(true);
        when(userMapper.findByAccount("user@example.com")).thenReturn(null);
        when(passwordEncoder.encode("secret123")).thenReturn("hashed-pw");
        doAnswer(inv -> {
            ((User) inv.getArgument(0)).setId(300L);
            return 1;
        }).when(userMapper).insert(any(User.class));
        when(userMapper.claimInitialDevice(300L)).thenReturn(1);

        Device prevDevice = device(400L, 99L, "uid-guest");
        User prevGuest = new User();
        prevGuest.setId(99L);
        when(deviceMapper.findByDeviceUid("uid-guest")).thenReturn(prevDevice);
        when(deviceMapper.findByIdForUpdate(400L)).thenReturn(prevDevice);
        when(userMapper.findById(99L)).thenReturn(prevGuest);
        when(deviceMapper.transferOwned(any(Device.class), eq(99L))).thenReturn(1);

        AuthResponse res = authService.register(req);

        ArgumentCaptor<User> userCaptor = ArgumentCaptor.forClass(User.class);
        verify(userMapper).insert(userCaptor.capture());
        assertThat(userCaptor.getValue().getEmail()).isEqualTo("user@example.com");
        assertThat(userCaptor.getValue().getPasswordHash()).isEqualTo("hashed-pw");
        assertThat(res.getUserId()).isEqualTo(300L);
        assertThat(res.getDeviceId()).isEqualTo(400L);
        assertThat(res.getGuestUserId()).isEqualTo(99L);
    }

    @Test
    void registerRejectsDeploymentModeBadCodeAndDuplicateAccount() {
        RegisterRequest req = new RegisterRequest();
        req.setAccount("13800138000");
        req.setCode("000000");
        req.setDeviceUid("uid-1");
        req.setPlatform("android");

        ReflectionTestUtils.setField(authService, "deploymentEnabled", true);
        assertBusinessError(() -> authService.register(req), ErrorCode.INVALID_PARAM);

        ReflectionTestUtils.setField(authService, "deploymentEnabled", false);
        when(verificationCodeService.verify("13800138000", "000000")).thenReturn(false);
        assertBusinessError(() -> authService.register(req), ErrorCode.INVALID_PARAM);

        when(verificationCodeService.verify("13800138000", "000000")).thenReturn(true);
        User duplicate = new User();
        duplicate.setId(1L);
        when(userMapper.findByAccount("13800138000")).thenReturn(duplicate);
        assertBusinessError(() -> authService.register(req), ErrorCode.INVALID_PARAM);
    }

    @Test
    void createSetupOwnerRequiresPasswordAndCreatesAccount() {
        assertBusinessError(() -> authService.createSetupOwner("owner@example.com", "   "), ErrorCode.INVALID_PARAM);

        when(userMapper.findByAccount("owner@example.com")).thenReturn(null);
        when(passwordEncoder.encode("StrongPass!1")).thenReturn("bcrypt-hash");
        doAnswer(inv -> {
            ((User) inv.getArgument(0)).setId(1L);
            return 1;
        }).when(userMapper).insert(any(User.class));

        Long ownerId = authService.createSetupOwner("owner@example.com", "StrongPass!1");

        assertThat(ownerId).isEqualTo(1L);
    }

    @Test
    void loginNormalModeCoversPasswordCodeAndErrorBranches() {
        User user = new User();
        user.setId(10L);
        user.setPhone("13900139000");
        user.setPasswordHash("encoded-pw");
        when(userMapper.findByAccount("13900139000")).thenReturn(user);
        when(userMapper.findByIdForUpdate(10L)).thenReturn(user);

        LoginRequest noCred = loginReq("13900139000", null, null);
        assertBusinessError(() -> authService.login(noCred), ErrorCode.INVALID_PARAM);

        LoginRequest wrongPw = loginReq("13900139000", "bad", null);
        when(passwordEncoder.matches("bad", "encoded-pw")).thenReturn(false);
        assertBusinessError(() -> authService.login(wrongPw), ErrorCode.INVALID_PARAM);

        LoginRequest badCode = loginReq("13900139000", null, "111111");
        when(verificationCodeService.verify("13900139000", "111111")).thenReturn(false);
        assertBusinessError(() -> authService.login(badCode), ErrorCode.INVALID_PARAM);

        LoginRequest okCode = loginReq("13900139000", null, "654321");
        when(verificationCodeService.verify("13900139000", "654321")).thenReturn(true);
        when(userMapper.claimInitialDevice(10L)).thenReturn(1);
        when(deviceMapper.findByDeviceUid("uid-login")).thenReturn(null);
        doAnswer(inv -> {
            ((Device) inv.getArgument(0)).setId(55L);
            return 1;
        }).when(deviceMapper).insert(any(Device.class));

        AuthResponse res = authService.login(okCode);
        assertThat(res.getUserId()).isEqualTo(10L);
        assertThat(res.getDeviceId()).isEqualTo(55L);
    }

    @Test
    void loginDeploymentModeEnforcesLimiterAndClearsBudgetOnSuccess() {
        ReflectionTestUtils.setField(authService, "deploymentEnabled", true);

        LoginRequest withCode = loginReq("owner@example.com", null, "123456");
        assertBusinessError(() -> authService.login(withCode), ErrorCode.INVALID_PARAM);

        User owner = new User();
        owner.setId(1L);
        owner.setEmail("owner@example.com");
        owner.setPasswordHash("encoded");
        when(deploymentAuthLimiter.sourceKey()).thenReturn("src-key");
        when(userMapper.findByAccount("owner@example.com")).thenReturn(owner);
        when(deploymentAuthLimiter.accountKey(1L, "owner@example.com")).thenReturn("acc-key");
        var badReservation = new DeploymentAuthLimiter.Reservation("src-key", "acc-key", "r:1:1", "r:1:1");
        var goodReservation = new DeploymentAuthLimiter.Reservation("src-key", "acc-key", "r:2:2", "r:2:2");
        when(deploymentAuthLimiter.reserve("src-key", "acc-key")).thenReturn(badReservation, goodReservation);

        LoginRequest badPw = loginReq("owner@example.com", "wrong", null);
        when(passwordEncoder.matches("wrong", "encoded")).thenReturn(false);
        assertBusinessError(() -> authService.login(badPw), ErrorCode.INVALID_PARAM);
        verify(deploymentAuthLimiter).reserve("src-key", "acc-key");
        verify(deploymentAuthLimiter).confirmFailure(badReservation);
        verify(deploymentAuthLimiter, never()).succeeded(any(DeploymentAuthLimiter.Reservation.class));

        LoginRequest okPw = loginReq("owner@example.com", "correct", null);
        when(passwordEncoder.matches("correct", "encoded")).thenReturn(true);
        when(userMapper.findByIdForUpdate(1L)).thenReturn(owner);
        when(userMapper.claimInitialDevice(1L)).thenReturn(1);
        Device okDevice = device(66L, 1L, "uid-login");
        when(deviceMapper.findByDeviceUid("uid-login")).thenReturn(null);
        doAnswer(inv -> {
            ((Device) inv.getArgument(0)).setId(66L);
            return 1;
        }).when(deviceMapper).insert(any(Device.class));

        AuthResponse res = authService.login(okPw);

        assertThat(res.getUserId()).isEqualTo(1L);
        assertThat(res.getDeviceId()).isEqualTo(66L);
        verify(deploymentAuthLimiter).succeeded(goodReservation);
    }

    @Test
    void loginDeploymentModePropagatesRateLimitBlockBeforeCheckingPassword() {
        ReflectionTestUtils.setField(authService, "deploymentEnabled", true);
        when(deploymentAuthLimiter.sourceKey()).thenReturn("src-blocked");
        doThrow(new BusinessException(ErrorCode.INVALID_PARAM, "登录尝试过多，请 1 分钟后重试"))
                .when(deploymentAuthLimiter).check("src-blocked");

        assertBusinessError(() -> authService.login(loginReq("owner@example.com", "pw", null)), ErrorCode.INVALID_PARAM);
        verify(userMapper, never()).findByAccount(any());
    }

    @Test
    void mergeValidatesGuestProofAndTransfersOwnedRecords() {
        Map<String, Long> noop = authService.merge(10L, null, null);
        assertThat(noop).containsEntry("mergedPlans", 0L).containsEntry("mergedSchedules", 0L).containsEntry("mergedJournals", 0L);

        User guest = new User();
        guest.setId(5L);
        when(userMapper.findById(5L)).thenReturn(guest);
        when(deviceMapper.existsOwnedDevice(10L, 77L)).thenReturn(true);
        UserContext.set(10L, 77L);

        // Wrong deviceId in proof must be rejected
        String otherDeviceToken = jwtUtil.generate(5L, 88L);
        assertBusinessError(() -> authService.merge(10L, 5L, otherDeviceToken), ErrorCode.UNAUTHORIZED);
        verify(mergeMapper, never()).transferPlans(any(), any());
        verify(mergeMapper, never()).transferJournals(any(), any());

        // Matching guest userId and deviceId succeeds
        String validGuestToken = jwtUtil.generate(5L, 77L);
        when(mergeMapper.transferPlans(5L, 10L)).thenReturn(3);
        when(mergeMapper.transferPlanTypes(5L, 10L)).thenReturn(2);
        when(mergeMapper.transferSchedules(5L, 10L)).thenReturn(4);
        when(mergeMapper.rekeyConflictingGuestJournals(5L, 10L)).thenReturn(1);
        when(mergeMapper.transferJournals(5L, 10L)).thenReturn(5);

        Map<String, Long> merged = authService.merge(10L, 5L, validGuestToken);

        assertThat(merged)
                .containsEntry("mergedPlans", 3L)
                .containsEntry("mergedPlanTypes", 2L)
                .containsEntry("mergedSchedules", 4L)
                .containsEntry("mergedJournals", 5L)
                .containsEntry("rekeyedJournals", 1L);
        verify(mergeMapper).clearGuestPlanTypes(5L);
        verify(mergeMapper).rekeyConflictingGuestJournals(5L, 10L);
        verify(mergeMapper).clearDuplicateGuestJournals(5L, 10L);
        verify(mergeMapper).reassignDeletedPlanTypes(10L);
    }

    @Test
    void backupPasswordSetResetAndSendCodeRespectModeRules() {
        BackupPasswordSetRequest setReq = new BackupPasswordSetRequest();
        setReq.setBackupPassword("backup-123");
        setReq.setSecurityQuestion("pet?");
        setReq.setSecurityAnswer("mimi");
        when(passwordEncoder.encode("backup-123")).thenReturn("hash-bp");
        when(passwordEncoder.encode("mimi")).thenReturn("hash-ans");

        authService.setBackupPassword(10L, setReq);
        verify(userMapper).updateBackupPassword(10L, "hash-bp", "pet?", "hash-ans");

        User user = new User();
        user.setId(10L);
        user.setEmail("u@example.com");
        user.setSecurityQuestion("pet?");
        user.setSecurityAnswerHash("hash-ans");
        when(userMapper.findByAccount("u@example.com")).thenReturn(user);
        when(passwordEncoder.matches("mimi", "hash-ans")).thenReturn(true);
        when(passwordEncoder.encode("new-bp")).thenReturn("hash-new-bp");

        BackupPasswordResetRequest resetReq = new BackupPasswordResetRequest();
        resetReq.setAccount("u@example.com");
        resetReq.setSecurityAnswer("mimi");
        resetReq.setNewBackupPassword("new-bp");
        authService.resetBackupPassword(resetReq);
        verify(userMapper).updateBackupPassword(10L, "hash-new-bp", "pet?", "hash-ans");

        SendCodeRequest sendReq = new SendCodeRequest();
        sendReq.setAccount("u@example.com");
        sendReq.setScene("login");
        authService.sendCode(sendReq);
        verify(verificationCodeService).issue("u@example.com");

        ReflectionTestUtils.setField(authService, "deploymentEnabled", true);
        assertBusinessError(() -> authService.sendCode(sendReq), ErrorCode.INVALID_PARAM);
    }

    @Test
    void getCurrentProfileMasksAccountsHandlesGuestAndIsolatesCrossUserDevice() {
        User owner = new User();
        owner.setId(10L);
        owner.setEmail("owner@example.org");
        owner.setPasswordHash("secret-bcrypt-hash");
        owner.setBackupPasswordHash("secret-backup-hash");
        owner.setSecurityAnswerHash("secret-answer-hash");
        Device webDevice = device(77L, 10L, "web-browser-1");
        webDevice.setDeviceName("Edge Desktop");
        webDevice.setPlatform("web");

        when(userMapper.findById(10L)).thenReturn(owner);
        when(deviceMapper.findById(77L)).thenReturn(webDevice);
        DeploymentMetadataProvider provider = () -> new DeploymentMetadataProvider.DeploymentMetadata(
                "我的知序", true, true, 10L, "2.5.0");
        ReflectionTestUtils.setField(authService, "deploymentMetadataProvider", provider);

        MeResponse ownerProfile = authService.getCurrentProfile(10L, 77L);
        assertThat(ownerProfile.getUserId()).isEqualTo(10L);
        assertThat(ownerProfile.getDeviceId()).isEqualTo(77L);
        assertThat(ownerProfile.getAccountMasked()).isEqualTo("ow***r@example.org");
        assertThat(ownerProfile.getUserType()).isEqualTo("OWNER");
        assertThat(ownerProfile.isGuest()).isFalse();
        assertThat(ownerProfile.getDeviceName()).isEqualTo("Edge Desktop");
        assertThat(ownerProfile.getDevicePlatform()).isEqualTo("web");
        assertThat(ownerProfile.getInstanceLabel()).isEqualTo("我的知序");
        assertThat(ownerProfile.isDeploymentEnabled()).isTrue();
        assertThat(ownerProfile.getVersion()).isEqualTo("2.5.0");

        // Non-owner account in initialized deployment mode must NOT be marked OWNER.
        User nonOwner = new User();
        nonOwner.setId(11L);
        nonOwner.setEmail("member@example.org");
        when(userMapper.findById(11L)).thenReturn(nonOwner);
        MeResponse nonOwnerProfile = authService.getCurrentProfile(11L, null);
        assertThat(nonOwnerProfile.getUserType()).isEqualTo("STANDARD");
        assertThat(nonOwnerProfile.isGuest()).isFalse();

        // Existing user before deployment initialization must NOT be marked OWNER.
        DeploymentMetadataProvider pendingProvider = () -> new DeploymentMetadataProvider.DeploymentMetadata(
                null, true, false, 10L, "2.5.0");
        ReflectionTestUtils.setField(authService, "deploymentMetadataProvider", pendingProvider);
        assertThat(authService.getCurrentProfile(10L, 77L).getUserType()).isEqualTo("STANDARD");
        ReflectionTestUtils.setField(authService, "deploymentMetadataProvider", provider);

        // Deleted/missing device must clear deviceId/deviceName/devicePlatform completely (never echo stale JWT did).
        when(deviceMapper.findById(99L)).thenReturn(null);
        MeResponse missingDevice = authService.getCurrentProfile(10L, 99L);
        assertThat(missingDevice.getDeviceId()).isNull();
        assertThat(missingDevice.getDeviceName()).isNull();
        assertThat(missingDevice.getDevicePlatform()).isNull();

        // Cross-user device must never leak deviceId/name/platform.
        Device otherUserDevice = device(88L, 999L, "other-device");
        otherUserDevice.setDeviceName("Other Phone");
        otherUserDevice.setPlatform("android");
        when(deviceMapper.findById(88L)).thenReturn(otherUserDevice);
        MeResponse isolated = authService.getCurrentProfile(10L, 88L);
        assertThat(isolated.getDeviceId()).isNull();
        assertThat(isolated.getDeviceName()).isNull();
        assertThat(isolated.getDevicePlatform()).isNull();

        // Guest user without metadata provider falls back cleanly.
        ReflectionTestUtils.setField(authService, "deploymentMetadataProvider", null);
        ReflectionTestUtils.setField(authService, "deploymentEnabled", false);
        User guest = new User();
        guest.setId(20L);
        when(userMapper.findById(20L)).thenReturn(guest);
        MeResponse guestProfile = authService.getCurrentProfile(20L, null);
        assertThat(guestProfile.isGuest()).isTrue();
        assertThat(guestProfile.getUserType()).isEqualTo("GUEST");
        assertThat(guestProfile.getAccountMasked()).isNull();
        assertThat(guestProfile.getInstanceLabel()).isNull();
        assertThat(guestProfile.isDeploymentEnabled()).isFalse();
        assertThat(guestProfile.getVersion()).isEqualTo("0.0.0-dev");

        // Masking edge cases (R4): normal, 8-digit phone, Unicode/Emoji, format controls, NBSP, domain labels, separator-dense phone.
        assertThat(AuthService.maskAccount("a@b.co", null)).isEqualTo("*@b.co");
        assertThat(AuthService.maskAccount("ab@b.co", null)).isEqualTo("a*@b.co");
        assertThat(AuthService.maskAccount("alex@b.co", null)).isEqualTo("a***@b.co");
        assertThat(AuthService.maskAccount("😀🎉abc@example.com", null)).isEqualTo("😀🎉***c@example.com");
        assertThat(AuthService.maskAccount("a@b@c.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("bad\nuser@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user\u200Bname@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user\u202Ename@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user\u00A0name@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("\uFEFFuser@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user@bad..com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user@-bad.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user@bad-.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user@" + "a".repeat(64) + ".com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user@example.123", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("user@localhost", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "13800138000")).isEqualTo("138****8000");
        assertThat(AuthService.maskAccount(null, "138-0013-8000")).isEqualTo("138****8000");
        assertThat(AuthService.maskAccount(null, "12345678")).isEqualTo("1****78");
        assertThat(AuthService.maskAccount(null, "1-2-3-4-5-6-7-8")).isEqualTo("1****78");
        assertThat(AuthService.maskAccount(null, "123456")).isEqualTo("1****56");
        assertThat(AuthService.maskAccount(null, "1234")).isEqualTo("****");
        assertThat(AuthService.maskAccount(null, "138--00138000")).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "-13800138000")).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "1234567890123456")).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "138\u00A000138000")).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "not-a-phone")).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "138\u000012345678")).isEqualTo("***");
        // R4: Leading/trailing ASCII control chars (\u0000/\t/\n/\r) are detected BEFORE outer ASCII space stripping -> "***".
        assertThat(AuthService.maskAccount("\u0000alice@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("alice@example.com\u0000", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("\talice@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("alice@example.com\n", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("\r\nalice@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount("\t\n", "13800138000")).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "\u000013800138000")).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "13800138000\u0000")).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "\t13800138000\n")).isEqualTo("***");
        assertThat(AuthService.maskAccount("\u00A0alice@example.com", null)).isEqualTo("***");
        // Outer ordinary ASCII spaces (' ') are tolerated and stripped cleanly, while inner spaces fail closed to "***".
        assertThat(AuthService.maskAccount("  alice@example.com  ", null)).isEqualTo("al***e@example.com");
        assertThat(AuthService.maskAccount(null, "  13800138000  ")).isEqualTo("138****8000");
        assertThat(AuthService.maskAccount("al ice@example.com", null)).isEqualTo("***");
        assertThat(AuthService.maskAccount(null, "138 00138000")).isEqualTo("***");

        // LoginRequest platform validation accepts web alongside android/ios/windows.
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            LoginRequest webReq = loginReq("owner@example.org", "pass", null);
            webReq.setPlatform("web");
            assertThat(validator.validate(webReq)).isEmpty();
            webReq.setPlatform("invalid-os");
            assertThat(validator.validate(webReq)).isNotEmpty();
        }

        // Missing user fails closed with UNAUTHORIZED.
        when(userMapper.findById(404L)).thenReturn(null);
        assertBusinessError(() -> authService.getCurrentProfile(404L, 1L), ErrorCode.UNAUTHORIZED);
        assertBusinessError(() -> authService.getCurrentProfile(null, 1L), ErrorCode.UNAUTHORIZED);
    }

    @Test
    void onlyFirstDeviceBecomesPrimaryOnLoginOrOrdinaryClaim() {
        User user = new User();
        user.setId(10L);
        user.setEmail("owner@example.org");
        user.setPasswordHash("encoded");
        user.setInitialDeviceClaimed(false);
        when(userMapper.findByAccount("owner@example.org")).thenReturn(user);
        when(userMapper.findByIdForUpdate(10L)).thenReturn(user);
        when(userMapper.claimInitialDevice(10L)).thenReturn(1);
        when(passwordEncoder.matches("pw", "encoded")).thenReturn(true);

        // 1. First device on account -> isPrimary = true
        when(deviceMapper.findByDeviceUid("uid-first")).thenReturn(null);
        when(deviceMapper.countByUserId(10L)).thenReturn(0);
        doAnswer(inv -> {
            ((Device) inv.getArgument(0)).setId(101L);
            return 1;
        }).when(deviceMapper).insert(any(Device.class));

        LoginRequest firstLogin = loginReq("owner@example.org", "pw", null);
        firstLogin.setDeviceUid("uid-first");
        firstLogin.setDeviceName("Chrome · Windows");
        firstLogin.setPlatform("web");
        authService.login(firstLogin);

        ArgumentCaptor<Device> insertedCaptor = ArgumentCaptor.forClass(Device.class);
        verify(deviceMapper).insert(insertedCaptor.capture());
        Device firstDevice = insertedCaptor.getValue();
        assertThat(firstDevice.getIsPrimary()).isTrue();
        assertThat(firstDevice.getDeviceName()).isEqualTo("Chrome · Windows");

        // 2. Second new device via direct claim -> isPrimary = false
        when(deviceMapper.findByDeviceUid("uid-second")).thenReturn(null);
        when(deviceMapper.countByUserId(10L)).thenReturn(1);
        var secondClaim = authService.bindDeviceForClaim("uid-second", "OPPO PJD110 · Android 15",
                "android", 10L, null, null, null, firstDevice.getId());

        assertThat(secondClaim.device().getIsPrimary()).isFalse();

        // 3. Previously anonymous device (was primary under guest user 999L) transfers to account 10L -> must become isPrimary = false
        Device guestDevice = device(303L, 999L, "uid-guest-transfer");
        guestDevice.setIsPrimary(true);
        guestDevice.setDeviceName("Old Guest Name");
        User guestUser = new User();
        guestUser.setId(999L);
        when(deviceMapper.findByDeviceUid("uid-guest-transfer")).thenReturn(guestDevice);
        when(deviceMapper.findByIdForUpdate(303L)).thenReturn(guestDevice);
        when(userMapper.findById(999L)).thenReturn(guestUser);
        when(deviceMapper.transferOwned(any(Device.class), eq(999L))).thenReturn(1);

        var transferred = authService.bindDeviceForClaim("uid-guest-transfer", "Xiaomi 24031PN0DC · Android 15",
                "android", 10L, null, null, null, firstDevice.getId());
        assertThat(transferred.transferredGuestUserId()).isEqualTo(999L);
        verify(deviceMapper).transferOwned(guestDevice, 999L);
        assertThat(guestDevice.getUserId()).isEqualTo(10L);
        assertThat(guestDevice.getIsPrimary()).isFalse();
        assertThat(guestDevice.getDeviceName()).isEqualTo("Xiaomi 24031PN0DC · Android 15");
        assertThat(guestDevice.getDeviceNameAuto()).isTrue();

        // Ordinary claims leave a primary-free account with existing devices in recovery.
        var thirdClaim = authService.bindDeviceForClaim("uid-third", "Edge · macOS",
                "web", 10L, null, null, null, guestDevice.getId());
        assertThat(thirdClaim.device().getIsPrimary()).isFalse();
    }

    @Test
    void loginRejectsCrossAccountDeviceUidTakeoverAndClearsOldNameOnGuestTransfer() {
        User targetAccount = new User();
        targetAccount.setId(20L);
        targetAccount.setEmail("b@example.org");
        targetAccount.setPasswordHash("encoded");
        targetAccount.setInitialDeviceClaimed(false);
        when(userMapper.findByAccount("b@example.org")).thenReturn(targetAccount);
        when(userMapper.findByIdForUpdate(20L)).thenReturn(targetAccount);
        when(userMapper.claimInitialDevice(20L)).thenReturn(1);
        when(passwordEncoder.matches("pw", "encoded")).thenReturn(true);

        // 1. Registered account A owns deviceUid -> account B login with same deviceUid must be rejected without mutating A's device
        User ownerA = new User();
        ownerA.setId(10L);
        ownerA.setEmail("a@example.org");
        Device deviceA = device(701L, 10L, "uid-owned-by-a");
        deviceA.setDeviceName("A 的设备");
        deviceA.setIsPrimary(true);
        when(deviceMapper.findByDeviceUid("uid-owned-by-a")).thenReturn(deviceA);
        when(deviceMapper.findByIdForUpdate(701L)).thenReturn(deviceA);
        when(userMapper.findById(10L)).thenReturn(ownerA);

        LoginRequest hijackAttempt = loginReq("b@example.org", "pw", null);
        hijackAttempt.setDeviceUid("uid-owned-by-a");
        hijackAttempt.setDeviceName("Attacker Device");
        assertBusinessError(() -> authService.login(hijackAttempt), ErrorCode.UNAUTHORIZED);
        verify(deviceMapper, never()).updateOwned(any());
        verify(deviceMapper, never()).transferOwned(any(), any());
        assertThat(deviceA.getUserId()).isEqualTo(10L);
        assertThat(deviceA.getDeviceName()).isEqualTo("A 的设备");

        // 2. Guest device transfer with blank incoming deviceName clears old guest device name (never inherits stale name)
        User guestOwner = new User();
        guestOwner.setId(998L);
        Device guestDevice = device(702L, 998L, "uid-guest-clear");
        guestDevice.setDeviceName("敏感旧设备名");
        guestDevice.setIsPrimary(true);
        when(deviceMapper.findByDeviceUid("uid-guest-clear")).thenReturn(guestDevice);
        when(deviceMapper.findByIdForUpdate(702L)).thenReturn(guestDevice);
        when(userMapper.findById(998L)).thenReturn(guestOwner);
        when(deviceMapper.transferOwned(any(Device.class), eq(998L))).thenReturn(1);

        LoginRequest guestTransferBlank = loginReq("b@example.org", "pw", null);
        guestTransferBlank.setDeviceUid("uid-guest-clear");
        guestTransferBlank.setDeviceName("   ");
        authService.login(guestTransferBlank);

        assertThat(guestDevice.getUserId()).isEqualTo(20L);
        assertThat(guestDevice.getDeviceName()).isNull();
        assertThat(guestDevice.getDeviceNameAuto()).isTrue();
        assertThat(guestDevice.getIsPrimary()).isTrue();
    }

    @Test
    void deviceNameRefreshesPlaceholdersAndAutoNamedDevicesWhileProtectingCustomPrefixAndInvalidUtf16() {
        User user = new User();
        user.setId(20L);
        user.setEmail("u20@example.org");
        user.setPasswordHash("encoded");
        when(userMapper.findByAccount("u20@example.org")).thenReturn(user);
        when(userMapper.findByIdForUpdate(20L)).thenReturn(user);
        when(passwordEncoder.matches("pw", "encoded")).thenReturn(true);
        when(deviceMapper.updateOwned(any(Device.class))).thenReturn(1);

        var kp = generateP256KeyPair();
        String pubBase64 = java.util.Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        LoginChallengeService challengeService = new LoginChallengeService();
        ReflectionTestUtils.setField(authService, "loginChallengeService", challengeService);

        // 1. Legacy placeholder ("Android" / "知序 Web 数字站" / "unknown" / "") with auto=true upgrades to concrete model via PoP
        for (String placeholder : java.util.List.of("Android", "知序 Web 数字站", "unknown", "")) {
            Device existing = device(501L, 20L, "uid-ph");
            existing.setDeviceName(placeholder);
            existing.setDeviceNameAuto(true);
            existing.setDevicePublicKey(pubBase64);
            existing.setIsPrimary(true);
            when(deviceMapper.findByDeviceUid("uid-ph")).thenReturn(existing);
            when(deviceMapper.findByIdForUpdate(501L)).thenReturn(existing);

            var chl = challengeService.issue("uid-ph");
            LoginRequest req = loginReq("u20@example.org", "pw", null);
            req.setDeviceUid("uid-ph");
            req.setDeviceName("OPPO PJD110 · Android 15");
            req.setChallengeId(chl.challengeId());
            req.setDeviceSignature(signP256(kp.getPrivate(),
                    "ORIVA-LOGIN-POP-V1\nu20@example.org\nuid-ph\n" + chl.challengeId() + "\n" + chl.challengeNonce()));
            authService.login(req);
            assertThat(existing.getDeviceName()).isEqualTo("OPPO PJD110 · Android 15");
            assertThat(existing.getDeviceNameAuto()).isTrue();
        }

        // 1b. Explicit manual lock (deviceNameAuto = false) protects even generic-looking/empty names
        assertThat(AuthService.shouldRefreshDeviceName("unknown", false, "OPPO PJD110 · Android 15")).isFalse();
        assertThat(AuthService.shouldRefreshDeviceName("", false, "OPPO PJD110 · Android 15")).isFalse();

        // 2. Auto-managed device (deviceNameAuto = true) refreshes naturally
        Device autoDevice = device(502L, 20L, "uid-os");
        autoDevice.setDeviceName("OPPO PJD110 · Android 14");
        autoDevice.setDeviceNameAuto(true);
        autoDevice.setDevicePublicKey(pubBase64);
        autoDevice.setIsPrimary(false);
        when(deviceMapper.findByDeviceUid("uid-os")).thenReturn(autoDevice);
        when(deviceMapper.findByIdForUpdate(502L)).thenReturn(autoDevice);
        var chlOs = challengeService.issue("uid-os");
        LoginRequest osUpgrade = loginReq("u20@example.org", "pw", null);
        osUpgrade.setDeviceUid("uid-os");
        osUpgrade.setDeviceName("OPPO PJD110 · Android 15");
        osUpgrade.setChallengeId(chlOs.challengeId());
        osUpgrade.setDeviceSignature(signP256(kp.getPrivate(),
                "ORIVA-LOGIN-POP-V1\nu20@example.org\nuid-os\n" + chlOs.challengeId() + "\n" + chlOs.challengeNonce()));
        authService.login(osUpgrade);
        assertThat(autoDevice.getDeviceName()).isEqualTo("OPPO PJD110 · Android 15");
        assertThat(autoDevice.getIsPrimary()).isFalse();

        // 3. Custom-renamed device (deviceNameAuto = false) is NEVER overwritten even if it shares the " · " prefix
        Device customNamed = device(503L, 20L, "uid-custom");
        customNamed.setDeviceName("OPPO PJD110 · 书房主力机");
        customNamed.setDeviceNameAuto(false);
        customNamed.setDevicePublicKey(pubBase64);
        customNamed.setIsPrimary(true);
        when(deviceMapper.findByDeviceUid("uid-custom")).thenReturn(customNamed);
        when(deviceMapper.findByIdForUpdate(503L)).thenReturn(customNamed);
        var chlCustom = challengeService.issue("uid-custom");
        LoginRequest customLogin = loginReq("u20@example.org", "pw", null);
        customLogin.setDeviceUid("uid-custom");
        customLogin.setDeviceName("OPPO PJD110 · Android 15");
        customLogin.setChallengeId(chlCustom.challengeId());
        customLogin.setDeviceSignature(signP256(kp.getPrivate(),
                "ORIVA-LOGIN-POP-V1\nu20@example.org\nuid-custom\n" + chlCustom.challengeId() + "\n" + chlCustom.challengeNonce()));
        authService.login(customLogin);
        assertThat(customNamed.getDeviceName()).isEqualTo("OPPO PJD110 · 书房主力机");
        assertThat(customNamed.getIsPrimary()).isTrue();

        // 4. Lone UTF-16 surrogates are stripped while valid supplementary pairs and <=80 length truncation stay valid UTF-16
        assertThat(AuthService.normalizeDeviceName("OPPO \uD83D PJD110 \uDE00 📱")).isEqualTo("OPPO  PJD110  📱");
        assertThat(AuthService.normalizeDeviceName("\uD83D\uDE00")).isEqualTo("😀");
        assertThat(AuthService.normalizeDeviceName("\uD83D\uDE00\uDE00\uD83D")).isEqualTo("😀");
        assertThat(AuthService.normalizeDeviceName("A".repeat(79) + "📱").length()).isEqualTo(79);

        // 5. touchAuthenticatedDeploymentDevice echoes token without TTL extension when public key is null and upgrades placeholder
        ReflectionTestUtils.setField(authService, "deploymentEnabled", true);
        String validToken = jwtUtil.generate(20L, 504L);
        MockHttpServletRequest httpReq = new MockHttpServletRequest();
        httpReq.addHeader("Authorization", "Bearer " + validToken);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(httpReq));

        Device depDevice = device(504L, 20L, "uid-dep-up");
        depDevice.setDeviceName("Android");
        depDevice.setDeviceNameAuto(true);
        when(deviceMapper.findByIdForUpdate(504L)).thenReturn(depDevice);
        when(deviceMapper.touch(eq(504L), eq(20L), any(LocalDateTime.class))).thenReturn(1);
        when(deviceMapper.updateDeviceName(eq(504L), eq(20L), any())).thenReturn(1);

        String longModel = "A".repeat(95) + " · Android 15";
        AuthResponse touchRes = authService.deviceRegister(deviceReq("uid-dep-up", longModel, "android"));
        assertThat(depDevice.getDeviceName()).hasSize(80);
        assertThat(touchRes.getToken()).isEqualTo(validToken);
        assertThat(touchRes.getDeviceUid()).isEqualTo("uid-dep-up");
        verify(deviceMapper).updateDeviceName(504L, 20L, "A".repeat(80));
    }

    @Test
    void claimedReplacementDeviceReturnsClaimedDeviceUidAndAllowsDirectRepeatPopLogin() {
        User user = new User();
        user.setId(30L);
        user.setEmail("reinstall@example.org");
        user.setPasswordHash("encoded");
        user.setInitialDeviceClaimed(true);
        when(userMapper.findByAccount("reinstall@example.org")).thenReturn(user);
        when(userMapper.findByIdForUpdate(30L)).thenReturn(user);
        when(passwordEncoder.matches("pw", "encoded")).thenReturn(true);

        var oldKp = generateP256KeyPair();
        String oldPub = java.util.Base64.getEncoder().encodeToString(oldKp.getPublic().getEncoded());
        Device oldDevice = device(901L, 30L, "android-hw-uid");
        oldDevice.setDevicePublicKey(oldPub);
        oldDevice.setIsPrimary(true);
        when(deviceMapper.findByDeviceUid("android-hw-uid")).thenReturn(oldDevice);
        when(deviceMapper.findByIdForUpdate(901L)).thenReturn(oldDevice);
        when(deviceMapper.countByUserId(30L)).thenReturn(1);
        doAnswer(inv -> {
            ((Device) inv.getArgument(0)).setId(902L);
            return 1;
        }).when(deviceMapper).insert(any(Device.class));

        var newKp = generateP256KeyPair();
        String newPub = java.util.Base64.getEncoder().encodeToString(newKp.getPublic().getEncoded());

        // Claiming replacement device for same userId allocates fresh claimed-* UID and returns it in AuthResponse
        AuthService.BindDeviceResult claimed = authService.bindDeviceForClaim(
                "android-hw-uid", "Pixel 9 · Android 15", "android",
                30L, newPub, "198.51.100.1", "Local", 901L);
        AuthResponse claimResp = authService.buildAuth(claimed.device(), claimed.transferredGuestUserId());

        String adoptedUid = claimResp.getDeviceUid();
        assertThat(adoptedUid).startsWith("claimed-").hasSize(40);
        assertThat(claimResp.getDeviceId()).isEqualTo(902L);

        // Subsequent PoP login adopting that claimed-* deviceUid + newKp succeeds directly (APPROVED, zero loop!)
        LoginChallengeService challengeService = new LoginChallengeService();
        ReflectionTestUtils.setField(authService, "loginChallengeService", challengeService);
        when(deviceMapper.findByDeviceUid(adoptedUid)).thenReturn(claimed.device());
        when(deviceMapper.findByIdForUpdate(902L)).thenReturn(claimed.device());
        when(deviceMapper.updateOwned(any(Device.class))).thenReturn(1);

        var chl = challengeService.issue(adoptedUid);
        LoginRequest repeatLogin = loginReq("reinstall@example.org", "pw", null);
        repeatLogin.setDeviceUid(adoptedUid);
        repeatLogin.setDevicePublicKey(newPub);
        repeatLogin.setChallengeId(chl.challengeId());
        repeatLogin.setDeviceSignature(signP256(newKp.getPrivate(),
                "ORIVA-LOGIN-POP-V1\nreinstall@example.org\n" + adoptedUid + "\n" + chl.challengeId() + "\n" + chl.challengeNonce()));

        AuthResponse repeatResp = authService.login(repeatLogin);
        assertThat(repeatResp.getApprovalStatus()).isEqualTo("APPROVED");
        assertThat(repeatResp.getDeviceId()).isEqualTo(902L);
        assertThat(repeatResp.getDeviceUid()).isEqualTo(adoptedUid);
        assertThat(repeatResp.getToken()).isNotBlank();
    }

    private static java.security.KeyPair generateP256KeyPair() {
        try {
            var kpg = java.security.KeyPairGenerator.getInstance("EC");
            kpg.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String signP256(java.security.PrivateKey key, String payload) {
        try {
            var sig = java.security.Signature.getInstance("SHA256withECDSA");
            sig.initSign(key);
            sig.update(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static DeviceRegisterRequest deviceReq(String uid, String name, String platform) {
        DeviceRegisterRequest req = new DeviceRegisterRequest();
        req.setDeviceUid(uid);
        req.setDeviceName(name);
        req.setPlatform(platform);
        return req;
    }

    private static LoginRequest loginReq(String account, String password, String code) {
        LoginRequest req = new LoginRequest();
        req.setAccount(account);
        req.setPassword(password);
        req.setCode(code);
        req.setDeviceUid("uid-login");
        req.setDeviceName("Phone");
        req.setPlatform("android");
        return req;
    }

    private static Device device(Long id, Long userId, String uid) {
        Device d = new Device();
        d.setId(id);
        d.setUserId(userId);
        d.setDeviceUid(uid);
        return d;
    }

    private static void assertBusinessError(Runnable action, ErrorCode expected) {
        assertThatThrownBy(action::run)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(expected.getCode()));
    }
}
