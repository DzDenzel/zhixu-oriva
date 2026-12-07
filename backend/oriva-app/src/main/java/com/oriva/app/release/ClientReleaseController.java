package com.oriva.app.release;

import com.oriva.common.ApiResponse;
import com.oriva.common.DeploymentMetadataProvider;
import com.oriva.common.ErrorCode;
import com.oriva.common.SemVerComparator;
import com.oriva.common.ServerVersionResolver;
import com.oriva.common.auth.RequireActiveDevice;
import com.oriva.common.web.ProtectedApiPreAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 客户端版本检测契约端点 {@code GET /api/v1/client/release}（§1.2）。
 */
@RestController
@RequestMapping("/api/v1/client")
public class ClientReleaseController {

    private static final Set<String> ALLOWED_QUERY_KEYS = Set.of("platform", "clientVersion", "versionCode");
    private static final Pattern CLIENT_VERSION_PATTERN = Pattern.compile("^[0-9A-Za-z.+-]{1,32}$");
    private static final Pattern VERSION_CODE_PATTERN = Pattern.compile("^[1-9][0-9]{0,8}$");
    private static final String DEFAULT_MIGRATION_VERSION = "13";
    private static final List<String> CAPABILITIES = List.of(
            "sse_v1",
            "device_approval_v1",
            "recycle_bin_v1",
            "deploy_wizard_v1"
    );

    private final DeploymentMetadataProvider metadataProvider;
    private final JdbcTemplate jdbc;
    private final BuildProperties buildProperties;

    @Value("${oriva.version:}")
    private String explicitVersion;

    @Value("${oriva.client.min-version:2.7.0}")
    private String minClientVersion = "2.7.0";

    @Value("${oriva.client.release-page-url:https://github.com/DzDenzel/zhixu-oriva/releases}")
    private String releasePageUrl = "https://github.com/DzDenzel/zhixu-oriva/releases";

    @Value("${oriva.client.android-download-url:}")
    private String androidDownloadUrl = "";

    @Autowired
    public ClientReleaseController(
            @Autowired(required = false) DeploymentMetadataProvider metadataProvider,
            @Autowired(required = false) JdbcTemplate jdbc,
            @Autowired(required = false) BuildProperties buildProperties) {
        this.metadataProvider = metadataProvider;
        this.jdbc = jdbc;
        this.buildProperties = buildProperties;
    }

    @RequireActiveDevice
    @GetMapping("/release")
    public ResponseEntity<ApiResponse<ClientReleaseView>> release(HttpServletRequest request) {
        if (ProtectedApiPreAuthFilter.hasMultipleAuthorizationHeaders(request)) {
            return badRequest("重复或非法的 Authorization 请求头");
        }
        Map<String, String> params;
        try {
            params = parseStrictQuery(request == null ? null : request.getQueryString());
        } catch (IllegalArgumentException invalid) {
            return badRequest("非法的查询参数");
        }

        String platform = params.get("platform");
        if (platform != null && (!"android".equals(platform) && !"web".equals(platform) || platform.length() > 16)) {
            return badRequest("非法的查询参数");
        }
        String clientVersion = params.get("clientVersion");
        if (clientVersion != null && !CLIENT_VERSION_PATTERN.matcher(clientVersion).matches()) {
            return badRequest("非法的查询参数");
        }
        String versionCode = params.get("versionCode");
        if (versionCode != null && !VERSION_CODE_PATTERN.matcher(versionCode).matches()) {
            return badRequest("非法的查询参数");
        }

        String serverVersion = resolveServerVersion();
        String minVer = (minClientVersion == null || minClientVersion.isBlank()) ? "2.7.0" : minClientVersion.trim();
        String comparison = SemVerComparator.evaluateComparison(clientVersion, minVer, serverVersion, serverVersion);
        String migrationVersion = resolveMigrationVersion();
        String validatedDownloadUrl = sanitizeDownloadUrl(androidDownloadUrl);
        String releaseUrl = sanitizeReleasePageUrl(releasePageUrl);

        ClientReleaseView view = new ClientReleaseView(
                serverVersion,
                minVer,
                serverVersion,
                migrationVersion,
                2,
                CAPABILITIES,
                comparison,
                releaseUrl,
                validatedDownloadUrl
        );
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.ok(view));
    }

    private String resolveServerVersion() {
        if (explicitVersion != null && !explicitVersion.isBlank()) {
            return explicitVersion.trim();
        }
        if (metadataProvider != null) {
            var metadata = metadataProvider.getMetadata();
            if (metadata != null && metadata.version() != null && !metadata.version().isBlank()) {
                return metadata.version().trim();
            }
        }
        return ServerVersionResolver.resolve(explicitVersion, buildProperties, ClientReleaseController.class);
    }

    private String resolveMigrationVersion() {
        if (jdbc == null) {
            return DEFAULT_MIGRATION_VERSION;
        }
        try {
            String ver = jdbc.queryForObject(
                    "SELECT version FROM flyway_schema_history WHERE success = TRUE AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1",
                    String.class
            );
            return (ver == null || ver.isBlank()) ? DEFAULT_MIGRATION_VERSION : ver.trim();
        } catch (Exception ignored) {
            return DEFAULT_MIGRATION_VERSION;
        }
    }

    static Map<String, String> parseStrictQuery(String rawQuery) {
        Map<String, String> result = new HashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return result;
        }
        if (rawQuery.length() > 1024) {
            throw new IllegalArgumentException("Query too long");
        }
        String[] pairs = rawQuery.split("&", -1);
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                throw new IllegalArgumentException("Empty query segment");
            }
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("Bare key or missing key");
            }
            String key = decodePercentSinglePass(pair.substring(0, eq));
            if (!ALLOWED_QUERY_KEYS.contains(key)) {
                throw new IllegalArgumentException("Unknown query key");
            }
            if (result.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate query key");
            }
            String value = decodePercentSinglePass(pair.substring(eq + 1));
            result.put(key, value);
        }
        return result;
    }

    private static String decodePercentSinglePass(String raw) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F || c >= 0x80) {
                throw new IllegalArgumentException("Disallowed raw character");
            }
            if (c == '%') {
                if (i + 2 >= raw.length()) {
                    throw new IllegalArgumentException("Truncated percent escape");
                }
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw new IllegalArgumentException("Invalid hex escape");
                }
                bytes.write((hi << 4) | lo);
                i += 2;
            } else {
                // '+' MUST NOT be decoded as space.
                bytes.write(c);
            }
        }
        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Invalid UTF-8 sequence", e);
        }
        for (int i = 0; i < decoded.length(); i++) {
            char ch = decoded.charAt(i);
            if (ch <= 0x1F || ch == 0x7F) {
                throw new IllegalArgumentException("Control character in decoded query");
            }
        }
        return decoded;
    }

    private static String sanitizeDownloadUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                return null;
            }
        }
        try {
            URI uri = URI.create(trimmed);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            if (uri.getRawUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            return trimmed;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String sanitizeReleasePageUrl(String raw) {
        String valid = sanitizeDownloadUrl(raw);
        return valid != null ? valid : "https://github.com/DzDenzel/zhixu-oriva/releases";
    }

    private static ResponseEntity<ApiResponse<ClientReleaseView>> badRequest(String message) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.INVALID_PARAM.getCode(), message));
    }

    public record ClientReleaseView(
            String serverVersion,
            String minClientVersion,
            String recommendedClientVersion,
            String migrationVersion,
            int apiContractVersion,
            List<String> capabilities,
            String comparison,
            String releasePageUrl,
            String androidDownloadUrl
    ) {
    }
}
