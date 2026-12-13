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
import com.oriva.account.entity.DeviceLoginApproval;
import com.oriva.account.entity.User;
import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.MergeMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ClientIpResolver;
import com.oriva.common.CoarseLocationResolver;
import com.oriva.common.DeploymentMetadataProvider;
import com.oriva.common.ErrorCode;
import com.oriva.common.ServerVersionResolver;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.DevicePresenceChecker;
import com.oriva.common.auth.EcdsaPopVerifier;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.auth.UserContext;
import com.oriva.common.web.ProtectedApiPreAuthFilter;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 认证与账号服务（v2.8：两阶段非重叠有序事务、ECDSA P-256 PoP、4b 新设备审批、严守单向锁序）。
 */
@Service
public class AuthService {

    private static final int MAX_DEVICE_NAME_LENGTH = 80;
    private static final int MAX_ACTIVE_PENDING_APPROVALS = 3;
    private static final int MAX_APPROVAL_CREATE_PER_10MIN = 5;
    private static final long APPROVAL_TTL_SECONDS = 300L;
    private static final String APPROVAL_CREATE_RATE_PREFIX = "approval:create:rate:";
    private static final Duration APPROVAL_CREATE_WINDOW = Duration.ofMinutes(10);
    private static final RedisScript<Long> APPROVAL_CREATE_RATE_SCRIPT = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 or redis.call('TTL', KEYS[1]) == -1 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private final UserMapper userMapper;
    private final DeviceMapper deviceMapper;
    private final MergeMapper mergeMapper;
    private final VerificationCodeService verificationCodeService;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final DeploymentAuthLimiter deploymentAuthLimiter;

    @Value("${oriva.deployment.enabled:false}")
    private boolean deploymentEnabled;

    @Value("${oriva.version:}")
    private String appVersion = "";

    @Autowired(required = false)
    private DeploymentMetadataProvider deploymentMetadataProvider;

    @Autowired(required = false)
    private BuildProperties buildProperties;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private LoginChallengeService loginChallengeService;

    @Autowired(required = false)
    private DeviceLoginApprovalMapper approvalMapper;

    @Autowired(required = false)
    private ApprovalAttemptRecorder approvalAttemptRecorder;

    @Autowired(required = false)
    private ClientIpResolver clientIpResolver;

    @Autowired(required = false)
    private StringRedisTemplate redis;

    @Autowired(required = false)
    private SseEventPublisher sseEventPublisher;

    @Autowired(required = false)
    private DevicePresenceChecker devicePresenceChecker;

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<Long, ApprovalCreateWindow> localApprovalCreates = new HashMap<>();

    @Autowired
    public AuthService(
            UserMapper userMapper,
            DeviceMapper deviceMapper,
            MergeMapper mergeMapper,
            VerificationCodeService verificationCodeService,
            PasswordEncoder passwordEncoder,
            JwtUtil jwtUtil,
            DeploymentAuthLimiter deploymentAuthLimiter) {
        this.userMapper = userMapper;
        this.deviceMapper = deviceMapper;
        this.mergeMapper = mergeMapper;
        this.verificationCodeService = verificationCodeService;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtil = jwtUtil;
        this.deploymentAuthLimiter = deploymentAuthLimiter;
    }

    public MeResponse getCurrentProfile(Long userId, Long deviceId) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        User user = userMapper.findById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        boolean guest = isAnonymousUser(user);
        Long resolvedDeviceId = null;
        String deviceName = null;
        String devicePlatform = null;
        if (deviceId != null) {
            Device device = deviceMapper.findById(deviceId);
            if (device != null && userId.equals(device.getUserId())) {
                resolvedDeviceId = device.getId();
                deviceName = device.getDeviceName();
                devicePlatform = device.getPlatform();
            }
        }
        String instanceLabel = null;
        boolean effectiveDeploymentEnabled = this.deploymentEnabled;
        boolean initialized = false;
        Long ownerUserId = null;
        String version = ServerVersionResolver.resolve(this.appVersion, this.buildProperties, AuthService.class);
        String instanceId = null;
        String relocationPublicKey = null;
        if (deploymentMetadataProvider != null) {
            DeploymentMetadataProvider.DeploymentMetadata metadata = deploymentMetadataProvider.getMetadata();
            if (metadata != null) {
                instanceLabel = metadata.instanceLabel();
                effectiveDeploymentEnabled = metadata.deploymentEnabled();
                initialized = metadata.initialized();
                ownerUserId = metadata.ownerUserId();
                if (hasText(metadata.version())) {
                    version = metadata.version();
                }
                instanceId = metadata.instanceId();
                relocationPublicKey = metadata.relocationPublicKey();
            }
        }
        String userType;
        if (guest) {
            userType = "GUEST";
        } else if (effectiveDeploymentEnabled && initialized && ownerUserId != null && ownerUserId.equals(user.getId())) {
            userType = "OWNER";
        } else {
            userType = "STANDARD";
        }
        return MeResponse.builder()
                .userId(user.getId())
                .deviceId(resolvedDeviceId)
                .accountMasked(maskAccount(user.getEmail(), user.getPhone()))
                .userType(userType)
                .guest(guest)
                .deviceName(deviceName)
                .devicePlatform(devicePlatform)
                .instanceLabel(instanceLabel)
                .deploymentEnabled(effectiveDeploymentEnabled)
                .version(version)
                .instanceId(instanceId)
                .relocationPublicKey(relocationPublicKey)
                .build();
    }

    static String maskAccount(String email, String phone) {
        if (email != null && !email.isEmpty()) {
            if (containsForbiddenRawControlOrNonAsciiSpace(email)) {
                return "***";
            }
            String stripped = stripOuterAsciiSpaces(email);
            if (!stripped.isEmpty()) {
                return maskEmail(stripped);
            }
        }
        if (phone != null && !phone.isEmpty()) {
            if (containsForbiddenRawControlOrNonAsciiSpace(phone)) {
                return "***";
            }
            String stripped = stripOuterAsciiSpaces(phone);
            if (!stripped.isEmpty()) {
                return maskPhone(stripped);
            }
        }
        return null;
    }

    private static String maskEmail(String trimmed) {
        if (containsForbiddenInvisibleOrSpace(trimmed)) {
            return "***";
        }
        int firstAt = trimmed.indexOf('@');
        int lastAt = trimmed.lastIndexOf('@');
        if (firstAt <= 0 || firstAt != lastAt || firstAt == trimmed.length() - 1) {
            return "***";
        }
        String local = trimmed.substring(0, firstAt);
        String domain = trimmed.substring(firstAt + 1);
        if (!isSafeEmailDomain(domain)) {
            return "***";
        }
        int[] localCps = local.codePoints().toArray();
        int len = localCps.length;
        if (len <= 1) {
            return "*@" + domain;
        }
        if (len == 2) {
            return sliceCodePoints(localCps, 0, 1) + "*@" + domain;
        }
        if (len <= 4) {
            return sliceCodePoints(localCps, 0, 1) + "***@" + domain;
        }
        return sliceCodePoints(localCps, 0, 2) + "***" + sliceCodePoints(localCps, len - 1, len) + "@" + domain;
    }

    private static String maskPhone(String trimmed) {
        if (containsForbiddenInvisibleOrSpace(trimmed)) {
            return "***";
        }
        if (!trimmed.matches("\\+?[0-9]+(?:-[0-9]+)*")) {
            return "***";
        }
        String digits = trimmed.replace("+", "").replace("-", "");
        int digitLen = digits.length();
        if (digitLen < 1 || digitLen > 15) {
            return "***";
        }
        if (digitLen <= 4) {
            return "****";
        }
        if (digitLen <= 8) {
            return digits.substring(0, 1) + "****" + digits.substring(digitLen - 2);
        }
        return digits.substring(0, 3) + "****" + digits.substring(digitLen - 4);
    }

    private static boolean containsForbiddenRawControlOrNonAsciiSpace(String value) {
        return value.codePoints().anyMatch(cp -> {
            if (cp == ' ') {
                return false;
            }
            return isForbiddenCodePoint(cp);
        });
    }

    private static String stripOuterAsciiSpaces(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) == ' ') {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean containsForbiddenInvisibleOrSpace(String value) {
        return value.codePoints().anyMatch(AuthService::isForbiddenCodePoint);
    }

    private static boolean isForbiddenCodePoint(int cp) {
        if (Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.FORMAT
                || type == Character.CONTROL
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.SURROGATE
                || type == Character.PRIVATE_USE
                || type == Character.UNASSIGNED;
    }

    private static boolean isSafeEmailDomain(String domain) {
        if (domain.isEmpty() || domain.length() > 253) {
            return false;
        }
        String[] labels = domain.split("\\.", -1);
        if (labels.length < 2) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) {
                return false;
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z')
                        || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9')
                        || c == '-';
                if (!ok) {
                    return false;
                }
            }
        }
        String tld = labels[labels.length - 1];
        return tld.length() >= 2 && tld.chars().anyMatch(Character::isLetter);
    }

    private static String sliceCodePoints(int[] cps, int startInclusive, int endExclusive) {
        return new String(cps, startInclusive, endExclusive - startInclusive);
    }

    /**
     * 设备注册/心跳：自建模式严格要求 PoP 或原样回显未绑钥旧令牌；非自建模式拆分为互不重叠两阶段有序事务 tx1 -> tx2，
     * 严禁在持有 devices FOR UPDATE 期间插入 users（R4-1 + R5-1）。
     */
    public AuthResponse deviceRegister(DeviceRegisterRequest req) {
        if (deploymentEnabled) {
            return executeInReadCommittedTx(() -> touchAuthenticatedDeploymentDevice(req));
        }

        String normalizedReqPubKey = validateOptionalPublicKey(req.getDevicePublicKey());
        String challengeNonce = consumeOptionalChallenge(req.getChallengeId(), req.getDeviceUid());

        // Phase 1 (tx1): 严格按 users FOR UPDATE -> devices FOR UPDATE 探查与合法匿名复用
        DevicePhase1Result phase1 = executeInReadCommittedTx(() -> {
            Device probe = deviceMapper.findByDeviceUid(req.getDeviceUid());
            if (probe == null) {
                return DevicePhase1Result.isolateOrNew(false, null);
            }
            User owner = userMapper.findByIdForUpdate(probe.getUserId());
            Device existing = deviceMapper.findByIdForUpdate(probe.getId());
            if (existing == null || owner == null || !owner.getId().equals(existing.getUserId()) || !isAnonymousUser(owner)) {
                // 严禁在 tx1 持 devices FOR UPDATE 期间插入 users；零写入退出释锁，交由 tx2 隔离新建！
                return DevicePhase1Result.isolateOrNew(true, null);
            }
            // 匿名游客设备
            if (hasText(existing.getDevicePublicKey())) {
                boolean hasSignature = hasText(req.getDeviceSignature());
                boolean targetsExistingKey = normalizedReqPubKey == null || normalizedReqPubKey.equals(existing.getDevicePublicKey());
                if (hasSignature && targetsExistingKey) {
                    if (challengeNonce == null) {
                        throw new BusinessException(ErrorCode.UNAUTHORIZED, "游客设备密钥持有证明校验失败");
                    }
                    String popMsg = guestReusePopPayload(existing.getDeviceUid(), req.getChallengeId(), challengeNonce);
                    if (!EcdsaPopVerifier.verify(existing.getDevicePublicKey(), popMsg, req.getDeviceSignature())) {
                        throw new BusinessException(ErrorCode.UNAUTHORIZED, "游客设备密钥持有证明校验失败");
                    }
                    if (deviceMapper.touch(existing.getId(), owner.getId(), LocalDateTime.now()) != 1) {
                        throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
                    }
                    refreshDeviceNameIfNeeded(existing, req.getDeviceName());
                    return DevicePhase1Result.reused(buildAuth(existing, null));
                }
                if (hasSignature && normalizedReqPubKey != null && !normalizedReqPubKey.equals(existing.getDevicePublicKey())) {
                    // 客户端重装并生成了全新密钥对 -> 先校验新公钥自证再交由 tx2 隔离新建 "anon-..." 行，绝不触碰原行
                    String popMsg = guestReusePopPayload(req.getDeviceUid(), req.getChallengeId(), challengeNonce);
                    if (challengeNonce == null || !EcdsaPopVerifier.verify(normalizedReqPubKey, popMsg, req.getDeviceSignature())) {
                        throw new BusinessException(ErrorCode.UNAUTHORIZED, "游客设备密钥持有证明校验失败");
                    }
                    return DevicePhase1Result.isolateOrNew(true, normalizedReqPubKey);
                }
                // 无存储密钥 PoP 时，零写入退出 tx1 释锁并交由 tx2 隔离新建 "anon-..." 行
                return DevicePhase1Result.isolateOrNew(true, null);
            }

            // 存量未绑公钥匿名游客设备
            if (normalizedReqPubKey != null) {
                if (challengeNonce == null || !hasText(req.getDeviceSignature())) {
                    throw new BusinessException(ErrorCode.UNAUTHORIZED, "游客设备密钥持有证明校验失败");
                }
                String popMsg = guestReusePopPayload(existing.getDeviceUid(), req.getChallengeId(), challengeNonce);
                if (!EcdsaPopVerifier.verify(normalizedReqPubKey, popMsg, req.getDeviceSignature())) {
                    throw new BusinessException(ErrorCode.UNAUTHORIZED, "游客设备密钥持有证明校验失败");
                }
                deviceMapper.bindPublicKeyIfNull(existing.getId(), owner.getId(), normalizedReqPubKey);
                existing.setDevicePublicKey(normalizedReqPubKey);
            }
            if (deviceMapper.touch(existing.getId(), owner.getId(), LocalDateTime.now()) != 1) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
            }
            refreshDeviceNameIfNeeded(existing, req.getDeviceName());
            return DevicePhase1Result.reused(buildAuth(existing, null));
        });

        if (phase1.response() != null) {
            return phase1.response();
        }

        // Phase 2 (tx2): tx1 已彻底退出释放全部行锁；零预持 devices 锁，严格按 INSERT users -> INSERT devices 顺序写入
        String verifiedNewPubKey = phase1.verifiedNewPubKey();
        if (verifiedNewPubKey == null && normalizedReqPubKey != null) {
            if (challengeNonce == null || !hasText(req.getDeviceSignature())) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备私钥持有证明验签失败");
            }
            String popMsg = guestReusePopPayload(req.getDeviceUid(), req.getChallengeId(), challengeNonce);
            if (!EcdsaPopVerifier.verify(normalizedReqPubKey, popMsg, req.getDeviceSignature())) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备私钥持有证明验签失败");
            }
            verifiedNewPubKey = normalizedReqPubKey;
        }
        final String finalPubKey = verifiedNewPubKey;
        final boolean forceIsolatedUid = phase1.isolateRequired();

        return executeInReadCommittedTx(() -> {
            User anonymous = new User();
            userMapper.insert(anonymous);
            String targetUid = forceIsolatedUid ? ("anon-" + UUID.randomUUID()) : req.getDeviceUid();
            if (!forceIsolatedUid) {
                userMapper.findByIdForUpdate(anonymous.getId());
                if (deviceMapper.findByDeviceUid(targetUid) != null) {
                    targetUid = "anon-" + UUID.randomUUID();
                }
            }
            Device created = insertNewDevice(
                    targetUid,
                    req.getDeviceName(),
                    req.getPlatform(),
                    anonymous.getId(),
                    finalPubKey,
                    null,
                    null,
                    null,
                    null
            );
            return buildAuth(created, null);
        });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AuthResponse register(RegisterRequest req) {
        if (deploymentEnabled) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "公开注册已关闭，请使用实例所有者账号登录");
        }
        if (!verificationCodeService.verify(req.getAccount(), req.getCode())) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "验证码错误或已过期");
        }
        String normalizedReqPubKey = validateOptionalPublicKey(req.getDevicePublicKey());
        String challengeNonce = consumeOptionalChallenge(req.getChallengeId(), req.getDeviceUid());
        String normalizedAccount = normalizeAccount(req.getAccount());

        User user = createAccount(req.getAccount(), req.getPassword());
        User lockedUser = userMapper.findByIdForUpdate(user.getId());
        if (userMapper.claimInitialDevice(user.getId()) != 1 && (transactionManager != null || lockedUser != null)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "首台设备配额状态异常，请重试");
        }

        Device probe = deviceMapper.findByDeviceUid(req.getDeviceUid());
        Device lockedExisting = probe != null ? deviceMapper.findByIdForUpdate(probe.getId()) : null;
        String verifiedPubKey = verifyTransferOrAttestOnRegister(
                lockedExisting, normalizedAccount, req.getDeviceUid(), normalizedReqPubKey,
                req.getChallengeId(), challengeNonce, req.getDeviceSignature());

        String ip = resolveCurrentIp();
        String loc = CoarseLocationResolver.resolveLocation(ip);
        BindDeviceResult bound = bindDeviceInternal(
                req.getDeviceUid(), req.getDeviceName(), req.getPlatform(), user.getId(),
                verifiedPubKey, ip, loc, null, lockedExisting);
        return buildAuth(bound.device(), bound.transferredGuestUserId());
    }

    /** Only the transaction-locked deployment setup service calls this controlled entry point. */
    @Transactional
    public Long createSetupOwner(String account, String password) {
        if (!hasText(password)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "所有者必须设置密码");
        }
        return createAccount(account, password).getId();
    }

    private User createAccount(String account, String password) {
        if (userMapper.findByAccount(account) != null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "账号已存在");
        }
        User user = new User();
        user.setInitialDeviceClaimed(false);
        if (isEmail(account)) {
            user.setEmail(account);
        } else {
            user.setPhone(account);
        }
        if (hasText(password)) {
            user.setPasswordHash(passwordEncoder.encode(password));
        }
        userMapper.insert(user);
        return user;
    }

    /**
     * 凭据登录（外层非事务编排 + 两阶段非重叠有序事务 tx1 -> tx2，严守 users -> device_login_approvals -> devices 单向锁序）。
     */
    public AuthResponse login(LoginRequest req) {
        rejectDeploymentCode(req.getCode());
        String source = deploymentEnabled ? deploymentAuthLimiter.sourceKey() : null;
        if (deploymentEnabled) {
            deploymentAuthLimiter.check(source);
        }
        User preReadUser = userMapper.findByAccount(req.getAccount());
        if (!deploymentEnabled) {
            if (preReadUser == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
            }
            if (hasText(req.getCode())) {
                if (!verificationCodeService.verify(req.getAccount(), req.getCode())) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "验证码错误或已过期");
                }
            } else if (hasText(req.getPassword())) {
                if (preReadUser.getPasswordHash() == null
                        || !passwordEncoder.matches(req.getPassword(), preReadUser.getPasswordHash())) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
                }
            } else {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "请提供密码或验证码");
            }
            return loginVerifiedAccount(req, preReadUser);
        }

        String account = deploymentAuthLimiter.accountKey(
                preReadUser == null ? null : preReadUser.getId(), req.getAccount());
        DeploymentAuthLimiter.Reservation reservation = deploymentAuthLimiter.reserve(source, account);
        boolean credentialRejected = false;
        boolean fullSucceeded = false;
        BusinessException rateLimitFailure = null;
        try {
            credentialRejected = preReadUser == null || !hasText(req.getPassword())
                    || preReadUser.getPasswordHash() == null
                    || !passwordEncoder.matches(req.getPassword(), preReadUser.getPasswordHash());
            if (credentialRejected) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
            }
            AuthResponse response = loginVerifiedAccount(req, preReadUser);
            fullSucceeded = response.getDeviceId() != null;
            return response;
        } catch (BusinessException failure) {
            if (failure.getCode() == ErrorCode.TOO_MANY_REQUESTS.getCode()) {
                rateLimitFailure = failure;
            }
            throw failure;
        } finally {
            try {
                finishAuthReservation(reservation, credentialRejected, fullSucceeded);
            } catch (RuntimeException reservationFailure) {
                if (rateLimitFailure == null) {
                    throw reservationFailure;
                }
                if (rateLimitFailure != reservationFailure) {
                    rateLimitFailure.addSuppressed(reservationFailure);
                }
            }
        }
    }

    private AuthResponse loginVerifiedAccount(LoginRequest req, User preReadUser) {
        final Long userId = preReadUser.getId();
        final String normalizedAccount = normalizeAccount(req.getAccount());
        final String normalizedReqPubKey = validateOptionalPublicKey(req.getDevicePublicKey());
        final String challengeNonce = consumeOptionalChallenge(req.getChallengeId(), req.getDeviceUid());
        final Claims incomingBearerClaims = extractValidFullBearerClaimsFromCurrentRequest();
        final String loginIp = resolveCurrentIp();
        final String coarseLocation = CoarseLocationResolver.resolveLocation(loginIp);

        // Phase 1 (tx1): 严格 users FOR UPDATE -> devices FOR UPDATE（零触碰 device_login_approvals!）
        LoginPhase1Result phase1 = executeInReadCommittedTx(() -> {
            User lockedFromForUpdate = userMapper.findByIdForUpdate(userId);
            boolean fromForUpdate = lockedFromForUpdate != null;
            User lockedUser = lockedFromForUpdate;
            if (lockedUser == null) {
                lockedUser = userMapper.findById(userId);
            }
            if (lockedUser == null && transactionManager == null) {
                lockedUser = preReadUser;
            }
            if (lockedUser == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
            }
            Device probe = deviceMapper.findByDeviceUid(req.getDeviceUid());
            Device existing = probe != null ? deviceMapper.findByIdForUpdate(probe.getId()) : null;

            String verifiedDevicePubKey = null;
            Long verifiedGuestUserId = null;

            if (existing != null) {
                if (!lockedUser.getId().equals(existing.getUserId())) {
                    User previousOwner = userMapper.findById(existing.getUserId());
                    if (!isAnonymousUser(previousOwner)) {
                        throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定其他账号，请更换设备或先在原账号解绑");
                    }
                    // R4-1: 已绑钥匿名游客设备转移/暴露 guestUserId 必须过存储密钥 PoP
                    if (hasText(existing.getDevicePublicKey())) {
                        if (challengeNonce == null || !hasText(req.getDeviceSignature())
                                || (normalizedReqPubKey != null && !normalizedReqPubKey.equals(existing.getDevicePublicKey()))) {
                            throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定其他密钥，请提供原设备私钥持有证明或更换设备标识");
                        }
                        String popMsg = loginPopPayload(normalizedAccount, req.getDeviceUid(), req.getChallengeId(), challengeNonce);
                        if (!EcdsaPopVerifier.verify(existing.getDevicePublicKey(), popMsg, req.getDeviceSignature())) {
                            throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定其他密钥，请提供原设备私钥持有证明或更换设备标识");
                        }
                        verifiedDevicePubKey = existing.getDevicePublicKey();
                        verifiedGuestUserId = previousOwner.getId();
                    } else {
                        verifiedGuestUserId = previousOwner.getId();
                        if (normalizedReqPubKey != null) {
                            verifiedDevicePubKey = verifyNewKeyAttestationForLogin(
                                    normalizedReqPubKey, normalizedAccount, req.getDeviceUid(),
                                    req.getChallengeId(), challengeNonce, req.getDeviceSignature());
                        }
                    }
                } else {
                    // 路径 B1: 已绑公钥设备强制单次 ECDSA P-256 PoP
                    if (hasText(existing.getDevicePublicKey())) {
                        if (challengeNonce != null && hasText(req.getDeviceSignature())
                                && (normalizedReqPubKey == null || normalizedReqPubKey.equals(existing.getDevicePublicKey()))) {
                            String popMsg = loginPopPayload(normalizedAccount, req.getDeviceUid(), req.getChallengeId(), challengeNonce);
                            if (EcdsaPopVerifier.verify(existing.getDevicePublicKey(), popMsg, req.getDeviceSignature())) {
                                BindDeviceResult bound = bindDeviceInternal(
                                        req.getDeviceUid(), req.getDeviceName(), req.getPlatform(),
                                        lockedUser.getId(), existing.getDevicePublicKey(), loginIp, coarseLocation, null, existing);
                                return LoginPhase1Result.issued(buildAuth(bound.device(), null));
                            }
                        }
                    } else if (incomingBearerClaims != null
                            && lockedUser.getId().equals(incomingBearerClaims.get("uid", Long.class))
                            && existing.getId().equals(incomingBearerClaims.get("did", Long.class))
                            && normalizedReqPubKey != null && challengeNonce != null && hasText(req.getDeviceSignature())) {
                        // 路径 B2: 使用同设备 JWT 与新密钥 PoP 为存量设备补绑公钥。
                        String popMsg = loginPopPayload(normalizedAccount, req.getDeviceUid(), req.getChallengeId(), challengeNonce);
                        if (EcdsaPopVerifier.verify(normalizedReqPubKey, popMsg, req.getDeviceSignature())) {
                            if (deviceMapper.bindPublicKeyIfNull(existing.getId(), lockedUser.getId(), normalizedReqPubKey) == 1) {
                                existing.setDevicePublicKey(normalizedReqPubKey);
                                BindDeviceResult bound = bindDeviceInternal(
                                        req.getDeviceUid(), req.getDeviceName(), req.getPlatform(),
                                        lockedUser.getId(), normalizedReqPubKey, loginIp, coarseLocation, null, existing);
                                return LoginPhase1Result.issued(buildAuth(bound.device(), null));
                            }
                        }
                    }
                    // 未通过同设备 PoP 时，审批单只能携带已验签的新密钥。
                    if (normalizedReqPubKey != null && !normalizedReqPubKey.equals(existing.getDevicePublicKey())) {
                        try {
                            verifiedDevicePubKey = verifyNewKeyAttestationForLogin(
                                    normalizedReqPubKey, normalizedAccount, req.getDeviceUid(),
                                    req.getChallengeId(), challengeNonce, req.getDeviceSignature());
                        } catch (BusinessException failedAttestation) {
                            return LoginPhase1Result.needApproval(null, null);
                        }
                    }
                    return LoginPhase1Result.needApproval(verifiedDevicePubKey, null);
                }
            } else if (normalizedReqPubKey != null) {
                verifiedDevicePubKey = verifyNewKeyAttestationForLogin(
                        normalizedReqPubKey, normalizedAccount, req.getDeviceUid(),
                        req.getChallengeId(), challengeNonce, req.getDeviceSignature());
            }

            // 免批条件 (a): V13 后新建账号首台设备（initial_device_claimed == 0 && devices 数 == 0）
            if (!Boolean.TRUE.equals(lockedUser.getInitialDeviceClaimed())
                    && deviceMapper.countByUserId(lockedUser.getId()) == 0) {
                if (userMapper.claimInitialDevice(lockedUser.getId()) != 1 && fromForUpdate) {
                    throw new BusinessException(ErrorCode.UNAUTHORIZED, "首台设备认领并发冲突，请重试");
                }
                BindDeviceResult bound = bindDeviceInternal(
                        req.getDeviceUid(), req.getDeviceName(), req.getPlatform(),
                        lockedUser.getId(), verifiedDevicePubKey, loginIp, coarseLocation, null, existing);
                return LoginPhase1Result.issued(buildAuth(bound.device(), bound.transferredGuestUserId()));
            }

            // 其余全部情形进入 4b 审批（tx1 零写入退出并彻底释放全部行锁！）
            return LoginPhase1Result.needApproval(verifiedDevicePubKey, verifiedGuestUserId);
        });

        if (phase1.authResponse() != null) {
            return phase1.authResponse();
        }

        // Phase 2 (tx2): 全新独立事务，严格按 users FOR UPDATE -> device_login_approvals FOR UPDATE 加锁（零 devices 锁!）
        if (approvalAttemptRecorder != null) {
            long waitSec = approvalAttemptRecorder.remainingCooldownSeconds(userId, loginIp);
            if (waitSec > 0L) {
                throw new BusinessException(
                        ErrorCode.TOO_MANY_REQUESTS,
                        ApprovalAttemptRecorder.formatCooldownMessage(waitSec));
            }
        }
        enforceApprovalCreationRateLimit(userId);
        if (approvalMapper == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "审批服务未初始化");
        }

        final String stashedPubKey = phase1.verifiedDevicePubKey();
        final Long stashedGuestUserId = phase1.verifiedGuestUserId();

        return executeInReadCommittedTx(() -> {
            userMapper.findByIdForUpdate(userId);
            approvalMapper.findPendingByUserIdForUpdate(userId);
            approvalMapper.expireTimedOutPendingForUser(userId);
            approvalMapper.expireOldPendingForDevice(userId, req.getDeviceUid());
            int activePending = approvalMapper.countActivePendingForUser(userId);
            if (activePending >= MAX_ACTIVE_PENDING_APPROVALS) {
                throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "待审批登录请求过多，请先处理或等待过期");
            }

            LocalDateTime now = LocalDateTime.now();
            LocalDateTime expiresAt = now.plusSeconds(APPROVAL_TTL_SECONDS);
            String requestId = "apr_" + UUID.randomUUID().toString().replace("-", "");
            String verificationCode = String.format("%06d", secureRandom.nextInt(1_000_000));
            String decisionNonce = "dn_" + UUID.randomUUID().toString().replace("-", "");
            String jti = UUID.randomUUID().toString().replace("-", "");
            String normalizedDeviceName = normalizeDeviceName(req.getDeviceName());
            String approvalLocation = CoarseLocationResolver.formatApprovalLocation(loginIp);

            DeviceLoginApproval approval = new DeviceLoginApproval();
            approval.setRequestId(requestId);
            approval.setUserId(userId);
            approval.setDeviceUid(req.getDeviceUid());
            approval.setDevicePublicKey(stashedPubKey);
            approval.setDeviceName(normalizedDeviceName);
            approval.setPlatform(req.getPlatform());
            approval.setLoginIp(loginIp);
            approval.setCoarseLocation(approvalLocation);
            approval.setVerificationCodeHash(hashVerificationCode(requestId, verificationCode));
            approval.setDecisionNonce(decisionNonce);
            approval.setPendingTokenJti(jti);
            approval.setGuestUserId(stashedGuestUserId);
            approval.setStatus("PENDING");
            approval.setExpiresAt(expiresAt);
            approvalMapper.insert(approval);

            String pendingToken = jwtUtil.generatePendingApprovalToken(
                    userId, requestId, jti, Duration.ofSeconds(APPROVAL_TTL_SECONDS));

            int onlineCount = countOnlineTrustedDevices(userId, now);
            boolean allOffline = onlineCount == 0;
            List<String> fallbackMethods = computeFallbackMethods();

            String loginAtIso = formatIsoOffset(now);
            String expiresAtIso = formatIsoOffset(expiresAt);
            String maskedIp = CoarseLocationResolver.maskIpForDisplay(loginIp);

            if (sseEventPublisher != null) {
                final var payload = new SseEventPublisher.ApprovalRequestedPayload(
                        requestId,
                        normalizedDeviceName,
                        req.getPlatform(),
                        loginAtIso,
                        maskedIp,
                        approvalLocation,
                        verificationCode,
                        decisionNonce,
                        expiresAtIso,
                        APPROVAL_TTL_SECONDS
                );
                runAfterCommit(() -> sseEventPublisher.publishApprovalRequested(userId, payload));
            }

            return AuthResponse.builder()
                    .token(null)
                    .userId(userId)
                    .deviceId(null)
                    .guestUserId(null)
                    .approvalStatus("PENDING_APPROVAL")
                    .approvalRequestId(requestId)
                    .pendingToken(pendingToken)
                    .verificationCode(verificationCode)
                    .expiresAt(expiresAtIso)
                    .expiresInSec(APPROVAL_TTL_SECONDS)
                    .onlineTrustedDeviceCount(onlineCount)
                    .allDevicesOffline(allOffline)
                    .fallbackMethods(fallbackMethods)
                    .build();
        });
    }

    @Transactional
    public Map<String, Long> merge(Long currentUserId, Long guestUserId, String guestToken) {
        Map<String, Long> result = new HashMap<>();
        if (guestUserId == null || guestUserId.equals(currentUserId)) {
            result.put("mergedPlans", 0L);
            result.put("mergedSchedules", 0L);
            result.put("mergedJournals", 0L);
            result.put("rekeyedJournals", 0L);
            return result;
        }
        Long currentDeviceId = UserContext.deviceId();
        if (currentDeviceId == null || !deviceMapper.existsOwnedDevice(currentUserId, currentDeviceId)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "当前设备会话无效");
        }
        User source = userMapper.findById(guestUserId);
        boolean permitted = false;
        try {
            var proof = jwtUtil.parse(guestToken);
            String guestScope = proof.get("scope", String.class);
            String guestApr = proof.get("apr", String.class);
            Long proofDid = proof.get("did", Long.class);
            permitted = isAnonymousUser(source)
                    && guestApr == null
                    && (guestScope == null || JwtUtil.SCOPE_FULL.equals(guestScope))
                    && guestUserId.equals(proof.get("uid", Long.class))
                    && proofDid != null
                    && Objects.equals(currentDeviceId, proofDid);
        } catch (Exception ignored) {
            // Missing, expired or forged source proof is never a merge grant.
        }
        if (!permitted) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "游客合并来源未验证，原内容已保留");
        }
        int plans = mergeMapper.transferPlans(guestUserId, currentUserId);
        result.put("mergedPlanTypes", (long) mergeMapper.transferPlanTypes(guestUserId, currentUserId));
        mergeMapper.clearGuestPlanTypes(guestUserId);
        result.put("mergedPlans", (long) plans);
        result.put("mergedSchedules", (long) mergeMapper.transferSchedules(guestUserId, currentUserId));
        int rekeyedJournals = mergeMapper.rekeyConflictingGuestJournals(guestUserId, currentUserId);
        int transferredJournals = mergeMapper.transferJournals(guestUserId, currentUserId);
        mergeMapper.clearDuplicateGuestJournals(guestUserId, currentUserId);
        result.put("rekeyedJournals", (long) rekeyedJournals);
        result.put("mergedJournals", (long) transferredJournals);
        mergeMapper.reassignDeletedPlanTypes(currentUserId);
        return result;
    }

    @Transactional
    public void setBackupPassword(Long userId, BackupPasswordSetRequest req) {
        userMapper.updateBackupPassword(userId,
                passwordEncoder.encode(req.getBackupPassword()),
                req.getSecurityQuestion(),
                hasText(req.getSecurityAnswer()) ? passwordEncoder.encode(req.getSecurityAnswer()) : null);
    }

    @Transactional
    public void resetBackupPassword(BackupPasswordResetRequest req) {
        rejectDeploymentCode(req.getCode());
        String source = deploymentEnabled ? deploymentAuthLimiter.sourceKey() : null;
        if (deploymentEnabled) {
            deploymentAuthLimiter.check(source);
        }
        User user = userMapper.findByAccount(req.getAccount());
        if (!deploymentEnabled) {
            if (user == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "账号不存在");
            }
            if (hasText(req.getCode())) {
                if (!verificationCodeService.verify(req.getAccount(), req.getCode())) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "验证码错误或已过期");
                }
            } else if (hasText(req.getSecurityAnswer())) {
                if (user.getSecurityAnswerHash() == null
                        || !passwordEncoder.matches(req.getSecurityAnswer(), user.getSecurityAnswerHash())) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "密保答案错误");
                }
            } else {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "请提供验证码或密保答案");
            }
            updateBackupPassword(req, user);
            return;
        }

        String account = deploymentAuthLimiter.accountKey(user == null ? null : user.getId(), req.getAccount());
        DeploymentAuthLimiter.Reservation reservation = deploymentAuthLimiter.reserve(source, account);
        boolean credentialRejected = false;
        try {
            credentialRejected = user == null || !hasText(req.getSecurityAnswer())
                    || user.getSecurityAnswerHash() == null
                    || !passwordEncoder.matches(req.getSecurityAnswer(), user.getSecurityAnswerHash());
            if (credentialRejected) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
            }
            if (updateBackupPassword(req, user) > 0) {
                runAfterCommit(() -> deploymentAuthLimiter.succeeded(reservation));
            }
        } finally {
            finishAuthReservation(reservation, credentialRejected, false);
        }
    }

    private int updateBackupPassword(BackupPasswordResetRequest req, User user) {
        return userMapper.updateBackupPassword(user.getId(),
                passwordEncoder.encode(req.getNewBackupPassword()),
                user.getSecurityQuestion(),
                user.getSecurityAnswerHash());
    }

    private void finishAuthReservation(DeploymentAuthLimiter.Reservation reservation,
                                       boolean credentialRejected, boolean fullSucceeded) {
        if (credentialRejected) {
            deploymentAuthLimiter.confirmFailure(reservation);
        } else if (fullSucceeded) {
            deploymentAuthLimiter.succeeded(reservation);
        } else {
            deploymentAuthLimiter.releaseReservation(reservation);
        }
    }

    public void sendCode(SendCodeRequest req) {
        rejectDeploymentCode("send");
        verificationCodeService.issue(req.getAccount());
    }

    private void rejectDeploymentCode(String code) {
        if (deploymentEnabled && hasText(code)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "自建实例不支持验证码，请使用账号密码");
        }
    }

    /**
     * 自建模式 /api/v1/auth/device 纵深防御：
     * 1. pending_approval 直接抛 1004；
     * 2. 已绑公钥设备必须通过单次 ECDSA P-256 PoP 验签，否则直接拒止 1001；
     * 3. 未绑公钥存量过渡设备严禁调用 jwtUtil.generate 延长 TTL——仅原样回显入参 Bearer 令牌。
     */
    private AuthResponse touchAuthenticatedDeploymentDevice(DeviceRegisterRequest req) {
        HttpServletRequest servletReq = currentServletRequest();
        if (ProtectedApiPreAuthFilter.hasMultipleAuthorizationHeaders(servletReq)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "重复或非法的 Authorization 请求头");
        }
        String authorization = servletReq != null ? servletReq.getHeader("Authorization") : null;
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
        }
        String incomingToken = authorization.substring(7);
        Long userId;
        Long deviceId;
        try {
            Claims claims = jwtUtil.parse(incomingToken);
            if (JwtUtil.isPendingApproval(claims)) {
                throw new BusinessException(ErrorCode.APPROVAL_REQUIRED);
            }
            if (!JwtUtil.isValidFullClaims(claims)) {
                throw new IllegalArgumentException("Invalid full token");
            }
            userId = claims.get("uid", Long.class);
            deviceId = claims.get("did", Long.class);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception invalidToken) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
        }

        Device existing = deviceMapper.findByIdForUpdate(deviceId);
        if (existing == null || !userId.equals(existing.getUserId())
                || (existing.getDeviceUid() != null && !req.getDeviceUid().equals(existing.getDeviceUid()))) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
        }

        if (hasText(existing.getDevicePublicKey())) {
            String challengeNonce = consumeOptionalChallenge(req.getChallengeId(), existing.getDeviceUid());
            if (challengeNonce == null || !hasText(req.getDeviceSignature())) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "已绑定密钥设备续签须提供设备私钥持有证明");
            }
            String popPayload = "ORIVA-DEVICE-TOUCH-POP-V1\n"
                    + userId + "\n"
                    + existing.getId() + "\n"
                    + existing.getDeviceUid() + "\n"
                    + req.getChallengeId().trim() + "\n"
                    + challengeNonce;
            if (!EcdsaPopVerifier.verify(existing.getDevicePublicKey(), popPayload, req.getDeviceSignature())) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "已绑定密钥设备续签须提供设备私钥持有证明");
            }
            if (deviceMapper.touch(existing.getId(), userId, LocalDateTime.now()) != 1) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
            }
            refreshDeviceNameIfNeeded(existing, req.getDeviceName());
            return buildAuth(existing, null);
        }

        if (deviceMapper.touch(existing.getId(), userId, LocalDateTime.now()) != 1) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
        }
        refreshDeviceNameIfNeeded(existing, req.getDeviceName());
        return AuthResponse.builder()
                .token(incomingToken)
                .userId(existing.getUserId())
                .deviceId(existing.getId())
                .deviceUid(existing.getDeviceUid())
                .guestUserId(null)
                .approvalStatus("APPROVED")
                .build();
    }

    /**
     * 全模块唯一正式 scope="full" JWT 签发出口（强制非空 userId + deviceId）。
     */
    public AuthResponse buildAuth(Device device, Long guestUserId) {
        if (device == null || device.getUserId() == null) {
            throw new IllegalStateException("Cannot mint full JWT without persisted userId and deviceId");
        }
        if (device.getId() == null) {
            if (transactionManager != null) {
                throw new IllegalStateException("Cannot mint full JWT without persisted userId and deviceId");
            }
            return AuthResponse.builder()
                    .token(jwtUtil.generate(device.getUserId(), null))
                    .userId(device.getUserId())
                    .deviceId(null)
                    .deviceUid(device.getDeviceUid())
                    .guestUserId(guestUserId)
                    .approvalStatus("APPROVED")
                    .build();
        }
        return AuthResponse.builder()
                .token(jwtUtil.generate(device.getUserId(), device.getId()))
                .userId(device.getUserId())
                .deviceId(device.getId())
                .deviceUid(device.getDeviceUid())
                .guestUserId(guestUserId)
                .approvalStatus("APPROVED")
                .build();
    }

    /**
     * 仅供 /claim 单事务或免批路径在已持有 users FOR UPDATE 锁下调用。
     */
    BindDeviceResult bindDeviceForClaim(String deviceUid, String deviceName, String platform, Long userId,
                                        String verifiedPublicKey, String loginIp, String coarseLocation,
                                        Long approvedByDeviceId) {
        Device probe = deviceMapper.findByDeviceUid(deviceUid);
        Device lockedExisting = probe != null ? deviceMapper.findByIdForUpdate(probe.getId()) : null;
        if (lockedExisting != null && userId.equals(lockedExisting.getUserId())) {
            String freshDeviceUid = "claimed-" + UUID.randomUUID().toString().replace("-", "");
            Device inserted = insertNewDevice(freshDeviceUid, deviceName, platform, userId,
                    verifiedPublicKey, LocalDateTime.now(), loginIp, coarseLocation, approvedByDeviceId);
            return new BindDeviceResult(inserted, null);
        }
        return bindDeviceInternal(deviceUid, deviceName, platform, userId,
                verifiedPublicKey, loginIp, coarseLocation, approvedByDeviceId, lockedExisting);
    }

    private BindDeviceResult bindDeviceInternal(String deviceUid, String deviceName, String platform, Long userId,
                                                String verifiedPublicKey, String loginIp, String coarseLocation,
                                                Long approvedByDeviceId, Device preLockedDevice) {
        LocalDateTime now = LocalDateTime.now();
        String normalizedName = normalizeDeviceName(deviceName);
        Device device = preLockedDevice;
        if (device == null) {
            Device inserted = insertNewDevice(
                    deviceUid, normalizedName, platform, userId,
                    verifiedPublicKey, now, loginIp, coarseLocation, approvedByDeviceId);
            return new BindDeviceResult(inserted, null);
        }
        if (userId.equals(device.getUserId())) {
            device.setIsPrimary(Boolean.TRUE.equals(device.getIsPrimary()));
            if (shouldRefreshDeviceName(device.getDeviceName(), device.getDeviceNameAuto(), normalizedName)) {
                device.setDeviceName(normalizedName);
                device.setDeviceNameAuto(true);
            }
            if (hasText(platform)) {
                device.setPlatform(platform);
            }
            if (!hasText(device.getDevicePublicKey()) && hasText(verifiedPublicKey)) {
                device.setDevicePublicKey(verifiedPublicKey);
                deviceMapper.bindPublicKeyIfNull(device.getId(), userId, verifiedPublicKey);
            }
            device.setLastOnlineAt(now);
            device.setLastLoginAt(now);
            if (hasText(loginIp)) {
                device.setLastLoginIp(loginIp);
            }
            if (hasText(coarseLocation)) {
                device.setLastLoginLocation(coarseLocation);
            }
            if (device.getApprovedAt() == null) {
                device.setApprovedAt(now);
            }
            if (approvedByDeviceId != null) {
                device.setApprovedByDeviceId(approvedByDeviceId);
            }
            if (deviceMapper.updateOwned(device) != 1) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
            }
            return new BindDeviceResult(device, null);
        }

        // Non-locking read of previousOwner to obey strict users -> devices lock order
        User previousOwner = userMapper.findById(device.getUserId());
        if (!isAnonymousUser(previousOwner)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定其他账号，请更换设备或先在原账号解绑");
        }
        // R4-1 + TOCTOU guard: 已绑密钥匿名游客行严禁无匹配存储密钥 PoP 转移
        if (hasText(device.getDevicePublicKey())) {
            if (!hasText(verifiedPublicKey) || !Objects.equals(device.getDevicePublicKey(), verifiedPublicKey)) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定游客密钥，转移设备须提供原设备私钥持有证明");
            }
        }
        device.setUserId(userId);
        device.setDeviceName(normalizedName);
        device.setDeviceNameAuto(true);
        device.setIsPrimary(deviceMapper.countByUserId(userId) == 0);
        if (hasText(platform)) {
            device.setPlatform(platform);
        }
        if (!hasText(device.getDevicePublicKey()) && hasText(verifiedPublicKey)) {
            device.setDevicePublicKey(verifiedPublicKey);
        }
        device.setLastOnlineAt(now);
        device.setLastLoginAt(now);
        device.setLastLoginIp(loginIp);
        device.setLastLoginLocation(coarseLocation);
        device.setApprovedAt(now);
        device.setApprovedByDeviceId(approvedByDeviceId);
        if (deviceMapper.transferOwned(device, previousOwner.getId()) != 1) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
        }
        return new BindDeviceResult(device, previousOwner.getId());
    }

    private Device insertNewDevice(String deviceUid, String rawOrNormalizedName, String platform, Long userId,
                                   String devicePublicKey, LocalDateTime loginAt, String loginIp,
                                   String loginLocation, Long approvedByDeviceId) {
        LocalDateTime now = LocalDateTime.now();
        Device device = new Device();
        device.setDeviceUid(deviceUid);
        device.setDevicePublicKey(devicePublicKey);
        device.setDeviceName(normalizeDeviceName(rawOrNormalizedName));
        device.setDeviceNameAuto(true);
        device.setPlatform(platform);
        device.setUserId(userId);
        device.setIsPrimary(deviceMapper.countByUserId(userId) == 0);
        device.setLastOnlineAt(now);
        device.setLastLoginAt(loginAt);
        device.setLastLoginIp(loginIp);
        device.setLastLoginLocation(loginLocation);
        device.setApprovedAt(loginAt != null ? loginAt : now);
        device.setApprovedByDeviceId(approvedByDeviceId);
        deviceMapper.insert(device);
        return device;
    }

    private String verifyTransferOrAttestOnRegister(Device lockedExisting, String normalizedAccount, String deviceUid,
                                                    String normalizedReqPubKey, String challengeId,
                                                    String challengeNonce, String deviceSignature) {
        if (lockedExisting != null) {
            User previousOwner = userMapper.findById(lockedExisting.getUserId());
            if (!isAnonymousUser(previousOwner)) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定其他账号，请更换设备或先在原账号解绑");
            }
            if (hasText(lockedExisting.getDevicePublicKey())) {
                if (challengeNonce == null || !hasText(deviceSignature)
                        || (normalizedReqPubKey != null && !normalizedReqPubKey.equals(lockedExisting.getDevicePublicKey()))) {
                    throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定游客密钥，转移设备须提供原设备私钥持有证明");
                }
                String popMsg = "ORIVA-REGISTER-POP-V1\n" + normalizedAccount + "\n" + deviceUid + "\n"
                        + challengeId.trim() + "\n" + challengeNonce;
                if (!EcdsaPopVerifier.verify(lockedExisting.getDevicePublicKey(), popMsg, deviceSignature)) {
                    throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定游客密钥，转移设备须提供原设备私钥持有证明");
                }
                return lockedExisting.getDevicePublicKey();
            }
        }
        if (normalizedReqPubKey != null) {
            if (challengeNonce == null || !hasText(deviceSignature)) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备私钥持有证明验签失败");
            }
            String popMsg = "ORIVA-REGISTER-POP-V1\n" + normalizedAccount + "\n" + deviceUid + "\n"
                    + challengeId.trim() + "\n" + challengeNonce;
            if (!EcdsaPopVerifier.verify(normalizedReqPubKey, popMsg, deviceSignature)) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备私钥持有证明验签失败");
            }
            return normalizedReqPubKey;
        }
        return null;
    }

    private String verifyNewKeyAttestationForLogin(String normalizedReqPubKey, String normalizedAccount, String deviceUid,
                                                   String challengeId, String challengeNonce, String deviceSignature) {
        if (challengeNonce == null || !hasText(deviceSignature)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备私钥持有证明验签失败");
        }
        String popMsg = loginPopPayload(normalizedAccount, deviceUid, challengeId, challengeNonce);
        if (!EcdsaPopVerifier.verify(normalizedReqPubKey, popMsg, deviceSignature)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备私钥持有证明验签失败");
        }
        return normalizedReqPubKey;
    }

    private String validateOptionalPublicKey(String rawPublicKey) {
        if (!hasText(rawPublicKey)) {
            return null;
        }
        String normalized = EcdsaPopVerifier.normalizeAndValidatePublicKey(rawPublicKey);
        if (normalized == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "设备公钥格式无效");
        }
        return normalized;
    }

    private String consumeOptionalChallenge(String challengeId, String deviceUid) {
        if (!hasText(challengeId) || loginChallengeService == null) {
            return null;
        }
        return loginChallengeService.consumeChallengeNonce(challengeId, deviceUid);
    }

    private static String loginPopPayload(String normalizedAccount, String deviceUid, String challengeId, String challengeNonce) {
        return "ORIVA-LOGIN-POP-V1\n" + normalizedAccount + "\n" + deviceUid + "\n"
                + (challengeId == null ? "" : challengeId.trim()) + "\n" + challengeNonce;
    }

    private static String guestReusePopPayload(String deviceUid, String challengeId, String challengeNonce) {
        return "ORIVA-GUEST-REUSE-POP-V1\n" + deviceUid + "\n"
                + (challengeId == null ? "" : challengeId.trim()) + "\n" + challengeNonce;
    }

    private Claims extractValidFullBearerClaimsFromCurrentRequest() {
        HttpServletRequest req = currentServletRequest();
        if (req == null || ProtectedApiPreAuthFilter.hasMultipleAuthorizationHeaders(req)) {
            return null;
        }
        String auth = req.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            return null;
        }
        try {
            Claims claims = jwtUtil.parse(auth.substring(7));
            return JwtUtil.isValidFullClaims(claims) ? claims : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private HttpServletRequest currentServletRequest() {
        var attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }

    private String resolveCurrentIp() {
        return clientIpResolver != null ? clientIpResolver.resolveCurrentIp() : null;
    }

    private void enforceApprovalCreationRateLimit(Long userId) {
        long count;
        if (redis == null) {
            if (deploymentEnabled) {
                throw ApprovalAttemptRecorder.limiterUnavailable();
            }
            count = incrementLocalApprovalCreates(userId);
        } else {
            count = ApprovalAttemptRecorder.executeLimiterScript(
                    redis, APPROVAL_CREATE_RATE_SCRIPT, List.of(APPROVAL_CREATE_RATE_PREFIX + userId),
                    Long.toString(APPROVAL_CREATE_WINDOW.toSeconds()));
        }
        if (count > MAX_APPROVAL_CREATE_PER_10MIN) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "登录确认请求过于频繁，请稍后再试");
        }
    }

    private long incrementLocalApprovalCreates(Long userId) {
        synchronized (localApprovalCreates) {
            long now = System.nanoTime();
            localApprovalCreates.values().removeIf(window -> now - window.expiresAt() >= 0);
            ApprovalCreateWindow window = localApprovalCreates.get(userId);
            long count = window == null ? 1 : window.count() + 1;
            long expiresAt = window == null ? now + APPROVAL_CREATE_WINDOW.toNanos() : window.expiresAt();
            localApprovalCreates.put(userId, new ApprovalCreateWindow(count, expiresAt));
            return count;
        }
    }

    private record ApprovalCreateWindow(long count, long expiresAt) {}

    int countOnlineTrustedDevices(Long userId, LocalDateTime now) {
        List<Device> devices = deviceMapper.findByUserId(userId);
        if (devices == null || devices.isEmpty()) {
            return 0;
        }
        LocalDateTime threshold = now.minusMinutes(5);
        int count = 0;
        for (Device d : devices) {
            if (d == null) {
                continue;
            }
            boolean sseOnline = devicePresenceChecker != null && d.getId() != null
                    && devicePresenceChecker.hasOnlineSsePresence(userId, d.getId());
            boolean recentOnline = d.getLastOnlineAt() != null && d.getLastOnlineAt().isAfter(threshold);
            if (sseOnline || recentOnline) {
                count++;
            }
        }
        return count;
    }

    List<String> computeFallbackMethods() {
        if (deploymentEnabled) {
            return List.of("ADMIN_CONSOLE");
        }
        if (verificationCodeService.isApprovalOtpDeliveryConfigured()) {
            return List.of("ACCOUNT_OTP");
        }
        return List.of();
    }

    private <T> T executeInReadCommittedTx(Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        return template.execute(status -> action.get());
    }

    private static void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private void refreshDeviceNameIfNeeded(Device existing, String rawDeviceName) {
        String normalizedName = normalizeDeviceName(rawDeviceName);
        if (shouldRefreshDeviceName(existing.getDeviceName(), existing.getDeviceNameAuto(), normalizedName)) {
            existing.setDeviceName(normalizedName);
            existing.setDeviceNameAuto(true);
            if (deviceMapper.updateDeviceName(existing.getId(), existing.getUserId(), normalizedName) != 1) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
            }
        }
    }

    private boolean isAnonymousUser(User user) {
        return user != null && !hasText(user.getPhone()) && !hasText(user.getEmail()) && !hasText(user.getPasswordHash());
    }

    static String normalizeDeviceName(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder cleaned = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); ) {
            char c = raw.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < raw.length() && Character.isLowSurrogate(raw.charAt(i + 1))) {
                    int cp = Character.toCodePoint(c, raw.charAt(i + 1));
                    if (!Character.isISOControl(cp)) {
                        cleaned.append(c).append(raw.charAt(i + 1));
                    }
                    i += 2;
                    continue;
                }
                i++;
                continue;
            }
            if (Character.isLowSurrogate(c)) {
                i++;
                continue;
            }
            if (!Character.isISOControl(c)) {
                cleaned.append(c);
            }
            i++;
        }
        String trimmed = cleaned.toString().trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() <= MAX_DEVICE_NAME_LENGTH) {
            return trimmed;
        }
        int end = MAX_DEVICE_NAME_LENGTH;
        if (Character.isHighSurrogate(trimmed.charAt(end - 1))) {
            end--;
        }
        String truncated = trimmed.substring(0, end).trim();
        return truncated.isEmpty() ? null : truncated;
    }

    static boolean shouldRefreshDeviceName(String currentName, Boolean autoManaged, String incomingName) {
        if (!hasText(incomingName) || Boolean.FALSE.equals(autoManaged)) {
            return false;
        }
        if (!hasText(currentName)
                || "Android".equals(currentName)
                || "知序 Web 数字站".equals(currentName)
                || "unknown".equalsIgnoreCase(currentName)) {
            return true;
        }
        return !incomingName.equals(currentName);
    }

    private static String normalizeAccount(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static boolean isEmail(String account) {
        return account != null && account.contains("@");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public static String hashVerificationCode(String requestId, String code) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((requestId + ":" + code).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String formatIsoOffset(LocalDateTime dt) {
        return dt.atZone(ZoneId.systemDefault()).toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    public record BindDeviceResult(Device device, Long transferredGuestUserId) {
    }

    private record DevicePhase1Result(AuthResponse response, boolean isolateRequired, String verifiedNewPubKey) {
        static DevicePhase1Result reused(AuthResponse response) {
            return new DevicePhase1Result(response, false, null);
        }

        static DevicePhase1Result isolateOrNew(boolean isolateRequired, String verifiedNewPubKey) {
            return new DevicePhase1Result(null, isolateRequired, verifiedNewPubKey);
        }
    }

    private record LoginPhase1Result(AuthResponse authResponse, String verifiedDevicePubKey, Long verifiedGuestUserId) {
        static LoginPhase1Result issued(AuthResponse response) {
            return new LoginPhase1Result(response, null, null);
        }

        static LoginPhase1Result needApproval(String verifiedDevicePubKey, Long verifiedGuestUserId) {
            return new LoginPhase1Result(null, verifiedDevicePubKey, verifiedGuestUserId);
        }
    }
}
