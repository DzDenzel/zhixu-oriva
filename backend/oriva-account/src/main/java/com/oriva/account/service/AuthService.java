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
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 认证与账号服务（account 模块）。
 */
@Service
@RequiredArgsConstructor
public class AuthService {

    private static final int MAX_DEVICE_NAME_LENGTH = 80;

    private final UserMapper userMapper;
    private final DeviceMapper deviceMapper;
    private final MergeMapper mergeMapper;
    private final VerificationCodeService verificationCodeService;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final DeploymentAuthLimiter deploymentAuthLimiter;

    @Value("${oriva.deployment.enabled:false}")
    private boolean deploymentEnabled;

    @Value("${oriva.version:2.5.0}")
    private String appVersion = "2.5.0";

    @Autowired(required = false)
    private DeploymentMetadataProvider deploymentMetadataProvider;

    public MeResponse getCurrentProfile(Long userId, Long deviceId) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        User user = userMapper.findById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        boolean guest = !hasText(user.getPhone()) && !hasText(user.getEmail());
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
        String version = hasText(this.appVersion) ? this.appVersion : "2.5.0";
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

    /**
     * 账号展示脱敏（REQ-041 R4）：
     * <ol>
     *   <li>先扫描原始未裁剪字符串：凡包含任意控制字符（含首尾 {@code \u0000}、{@code \t}、{@code \r}、{@code \n}）、
     *       Unicode 格式控制符（{@code \p{Cf}}）、不换行空格或非 ASCII 空白，立即整体掩码为 {@code "***"}；</li>
     *   <li>仅兼容剥离外层常规普通 ASCII 空格（{@code ' '}，U+0020），避免 {@link String#trim()} 误吞 {@code <= U+0020} 控制字符；</li>
     *   <li>主体内部残留普通空格或格式畸形时同样整体回退为 {@code "***"}。</li>
     * </ol>
     */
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
        // 严禁连续分隔符或首尾连字符，仅允许可选前导 '+' 与单连字符分隔的数字组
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

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AuthResponse deviceRegister(DeviceRegisterRequest req) {
        if (deploymentEnabled) {
            return touchAuthenticatedDeploymentDevice(req);
        }
        Device probe = deviceMapper.findByDeviceUid(req.getDeviceUid());
        if (probe != null) {
            User owner = userMapper.findByIdForUpdate(probe.getUserId());
            Device existing = deviceMapper.findByIdForUpdate(probe.getId());
            if (existing != null && owner != null && owner.getId().equals(existing.getUserId()) && isAnonymousUser(owner)) {
                if (deviceMapper.touch(existing.getId(), owner.getId(), LocalDateTime.now()) != 1) {
                    throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
                }
                refreshDeviceNameIfNeeded(existing, req.getDeviceName());
                return buildAuth(existing, null);
            }
            // 已归属正式账号或转绑中的 deviceUid 绝不允许被匿名入口抢占或转绑，仅颁发独立的全新匿名行（如卸载重装后）。
            User anonymous = new User();
            userMapper.insert(anonymous);
            Device isolated = insertNewDevice(
                    "anon-" + UUID.randomUUID(),
                    req.getDeviceName(),
                    req.getPlatform(),
                    anonymous.getId());
            return buildAuth(isolated, null);
        }
        User anonymous = new User();
        userMapper.insert(anonymous);
        Device device = bindDevice(req.getDeviceUid(), req.getDeviceName(), req.getPlatform(), anonymous.getId());
        return buildAuth(device, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AuthResponse register(RegisterRequest req) {
        if (deploymentEnabled) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "公开注册已关闭，请使用实例所有者账号登录");
        }
        if (!verificationCodeService.verify(req.getAccount(), req.getCode())) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "验证码错误或已过期");
        }
        User user = createAccount(req.getAccount(), req.getPassword());
        userMapper.findByIdForUpdate(user.getId());
        Long guestUserId = resolveGuestUserId(req.getDeviceUid(), user.getId());
        Device device = bindDevice(req.getDeviceUid(), req.getDeviceName(), req.getPlatform(), user.getId());
        return buildAuth(device, guestUserId);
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

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AuthResponse login(LoginRequest req) {
        rejectDeploymentCode(req.getCode());
        String source = deploymentEnabled ? deploymentAuthLimiter.sourceKey() : null;
        if (deploymentEnabled) deploymentAuthLimiter.check(source);
        User user = userMapper.findByAccount(req.getAccount());
        String account = deploymentEnabled ? deploymentAuthLimiter.accountKey(user == null ? null : user.getId(), req.getAccount()) : null;
        if (deploymentEnabled) {
            deploymentAuthLimiter.reserve(source, account);
            if (user == null || !hasText(req.getPassword()) || user.getPasswordHash() == null
                    || !passwordEncoder.matches(req.getPassword(), user.getPasswordHash())) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
            }
        } else {
            if (user == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
            }
            if (hasText(req.getCode())) {
                if (!verificationCodeService.verify(req.getAccount(), req.getCode())) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "验证码错误或已过期");
                }
            } else if (hasText(req.getPassword())) {
                if (user.getPasswordHash() == null || !passwordEncoder.matches(req.getPassword(), user.getPasswordHash())) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
                }
            } else {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "请提供密码或验证码");
            }
        }
        userMapper.findByIdForUpdate(user.getId());
        Long guestUserId = resolveGuestUserId(req.getDeviceUid(), user.getId());
        Device device = bindDevice(req.getDeviceUid(), req.getDeviceName(), req.getPlatform(), user.getId());
        if (deploymentEnabled) deploymentAuthLimiter.succeeded(source, account);
        return buildAuth(device, guestUserId);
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
        User source = userMapper.findById(guestUserId);
        boolean permitted = false;
        try {
            var proof = jwtUtil.parse(guestToken);
            permitted = source != null && source.getPhone() == null && source.getEmail() == null
                    && guestUserId.equals(proof.get("uid", Long.class))
                    && java.util.Objects.equals(com.oriva.common.auth.UserContext.deviceId(), proof.get("did", Long.class))
                    && proof.get("did", Long.class) != null;
        } catch (Exception ignored) { /* Missing, expired or forged source proof is never a merge grant. */ }
        if (!permitted) throw new BusinessException(ErrorCode.UNAUTHORIZED, "游客合并来源未验证，原内容已保留");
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
        if (deploymentEnabled) deploymentAuthLimiter.check(source);
        User user = userMapper.findByAccount(req.getAccount());
        String account = deploymentEnabled ? deploymentAuthLimiter.accountKey(user == null ? null : user.getId(), req.getAccount()) : null;
        if (deploymentEnabled) {
            deploymentAuthLimiter.reserve(source, account);
            if (user == null || !hasText(req.getSecurityAnswer()) || user.getSecurityAnswerHash() == null
                    || !passwordEncoder.matches(req.getSecurityAnswer(), user.getSecurityAnswerHash())) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "账号或密码错误");
            }
        } else {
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
        }
        userMapper.updateBackupPassword(user.getId(),
                passwordEncoder.encode(req.getNewBackupPassword()),
                user.getSecurityQuestion(),
                user.getSecurityAnswerHash());
        if (deploymentEnabled) deploymentAuthLimiter.succeeded(source, account);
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

    private AuthResponse touchAuthenticatedDeploymentDevice(DeviceRegisterRequest req) {
        var attributes = RequestContextHolder.getRequestAttributes();
        String authorization = attributes instanceof ServletRequestAttributes servlet
                ? servlet.getRequest().getHeader("Authorization") : null;
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
        }
        Long userId;
        Long deviceId;
        try {
            var claims = jwtUtil.parse(authorization.substring(7));
            userId = claims.get("uid", Long.class);
            deviceId = claims.get("did", Long.class);
            if (userId == null || deviceId == null) throw new IllegalArgumentException("Missing identity");
        } catch (Exception invalidToken) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
        }
        Device existing = deviceMapper.findByIdForUpdate(deviceId);
        if (existing == null || !userId.equals(existing.getUserId())
                || (existing.getDeviceUid() != null && !req.getDeviceUid().equals(existing.getDeviceUid()))) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
        }
        if (deviceMapper.touch(existing.getId(), userId, LocalDateTime.now()) != 1) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请使用账号密码登录自建实例");
        }
        refreshDeviceNameIfNeeded(existing, req.getDeviceName());
        return buildAuth(existing, null);
    }

    private AuthResponse buildAuth(Device device, Long guestUserId) {
        return AuthResponse.builder()
                .token(jwtUtil.generate(device.getUserId(), device.getId()))
                .userId(device.getUserId())
                .deviceId(device.getId())
                .guestUserId(guestUserId)
                .build();
    }

    private Long resolveGuestUserId(String deviceUid, Long accountUserId) {
        Device existing = deviceMapper.findByDeviceUid(deviceUid);
        if (existing == null || existing.getUserId().equals(accountUserId)) {
            return null;
        }
        User previous = userMapper.findById(existing.getUserId());
        if (isAnonymousUser(previous)) {
            return previous.getId();
        }
        return null;
    }

    private Device bindDevice(String deviceUid, String deviceName, String platform, Long userId) {
        userMapper.findByIdForUpdate(userId);
        Device probe = deviceMapper.findByDeviceUid(deviceUid);
        LocalDateTime now = LocalDateTime.now();
        String normalizedName = normalizeDeviceName(deviceName);
        if (probe == null) {
            return insertNewDevice(deviceUid, normalizedName, platform, userId);
        }
        Device device = deviceMapper.findByIdForUpdate(probe.getId());
        if (device == null) {
            return insertNewDevice(deviceUid, normalizedName, platform, userId);
        }
        if (userId.equals(device.getUserId())) {
            device.setIsPrimary(!hasPrimaryDevice(userId, device.getId()));
            if (shouldRefreshDeviceName(device.getDeviceName(), device.getDeviceNameAuto(), normalizedName)) {
                device.setDeviceName(normalizedName);
                device.setDeviceNameAuto(true);
            }
            if (hasText(platform)) {
                device.setPlatform(platform);
            }
            device.setLastOnlineAt(now);
            if (deviceMapper.updateOwned(device) != 1) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
            }
            return device;
        }
        User previousOwner = userMapper.findById(device.getUserId());
        if (!isAnonymousUser(previousOwner)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "该设备已绑定其他账号，请更换设备或先在原账号解绑");
        }
        // 仅允许转移无主匿名游客设备：转绑时清空旧设备名（不继承原匿名端名称）并重算主设备标记。
        device.setUserId(userId);
        device.setDeviceName(normalizedName);
        device.setDeviceNameAuto(true);
        device.setIsPrimary(!hasPrimaryDevice(userId, null));
        if (hasText(platform)) {
            device.setPlatform(platform);
        }
        device.setLastOnlineAt(now);
        if (deviceMapper.transferOwned(device, previousOwner.getId()) != 1) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备归属状态已变更，请重试");
        }
        return device;
    }

    private Device insertNewDevice(String deviceUid, String rawOrNormalizedName, String platform, Long userId) {
        Device device = new Device();
        device.setDeviceUid(deviceUid);
        device.setDeviceName(normalizeDeviceName(rawOrNormalizedName));
        device.setDeviceNameAuto(true);
        device.setPlatform(platform);
        device.setUserId(userId);
        device.setIsPrimary(!hasPrimaryDevice(userId, null));
        device.setLastOnlineAt(LocalDateTime.now());
        deviceMapper.insert(device);
        return device;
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
        return user != null && !hasText(user.getPhone()) && !hasText(user.getEmail());
    }

    private boolean hasPrimaryDevice(Long userId, Long excludeDeviceId) {
        var devices = deviceMapper.findByUserId(userId);
        if (devices == null || devices.isEmpty()) {
            return false;
        }
        for (Device candidate : devices) {
            if (candidate == null) {
                continue;
            }
            if (excludeDeviceId != null && excludeDeviceId.equals(candidate.getId())) {
                continue;
            }
            if (Boolean.TRUE.equals(candidate.getIsPrimary())) {
                return true;
            }
        }
        return false;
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

    static boolean shouldRefreshDeviceName(String currentName, Boolean deviceNameAuto, String incomingNormalized) {
        if (incomingNormalized == null || incomingNormalized.isBlank()) {
            return false;
        }
        if (Boolean.FALSE.equals(deviceNameAuto)) {
            return false;
        }
        String current = currentName == null ? "" : currentName.trim();
        if (current.isEmpty()) {
            return true;
        }
        if (current.equals(incomingNormalized)) {
            return false;
        }
        if (isGenericDeviceName(current)) {
            return !isGenericDeviceName(incomingNormalized);
        }
        if (isGenericDeviceName(incomingNormalized)) {
            return false;
        }
        return Boolean.TRUE.equals(deviceNameAuto);
    }

    private static boolean isGenericDeviceName(String name) {
        if (name == null || name.isBlank()) {
            return true;
        }
        String trimmed = name.trim();
        return trimmed.equalsIgnoreCase("android")
                || trimmed.equalsIgnoreCase("unknown")
                || trimmed.equalsIgnoreCase("web")
                || "知序 Web 数字站".equals(trimmed)
                || "知序 Web".equals(trimmed);
    }

    private boolean isEmail(String account) {
        return account != null && account.contains("@");
    }

    private boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
