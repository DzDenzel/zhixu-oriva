package com.oriva.app.setup;

import com.oriva.common.ApiResponse;
import com.oriva.common.auth.UserContext;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Objects;

/**
 * 已认证实例密码学身份与域名/IP 安全迁移证明接口（v2.7）。
 */
@RestController
@RequestMapping("/api/v1/instance")
public class InstanceIdentityController {

    private final InstanceIdentityService identityService;

    public InstanceIdentityController(InstanceIdentityService identityService) {
        this.identityService = identityService;
    }

    public record InstanceIdentityView(
            String instanceId,
            String relocationPublicKey,
            boolean initialized,
            String instanceLabel,
            String challengeNonce,
            String challengeSignature
    ) {}

    public record RelocationProofRequest(String targetOrigin) {}

    public record RelocationVerifyRequest(
            String proof,
            InstanceIdentityService.RelocationProofPayload payload
    ) {}

    @GetMapping("/identity")
    public ResponseEntity<ApiResponse<InstanceIdentityView>> identity(
            @RequestParam(value = "nonce", required = false) String nonce) {
        var result = identityService.ensureIdentityWithChallenge(nonce);
        var identity = result.identity();
        var view = new InstanceIdentityView(
                identity.instanceId(),
                identity.relocationPublicKey(),
                identity.initialized(),
                identity.instanceLabel(),
                result.challengeNonce(),
                result.challengeSignature()
        );
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(ApiResponse.ok(view));
    }

    @PostMapping("/relocation-proof")
    public ResponseEntity<ApiResponse<InstanceIdentityService.RelocationProofResult>> issueProof(
            @RequestBody(required = false) RelocationProofRequest request) {
        String targetOrigin = request == null ? null : request.targetOrigin();
        var result = identityService.issueRelocationProof(UserContext.userId(), targetOrigin);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(ApiResponse.ok(result));
    }

    @PostMapping("/relocation-verify")
    public ResponseEntity<ApiResponse<InstanceIdentityService.VerificationResult>> verifyProof(
            @RequestBody(required = false) RelocationVerifyRequest request) {
        var result = request == null
                ? new InstanceIdentityService.VerificationResult(false, "迁移证明缺少必要字段")
                : identityService.verifyRelocationProof(request.proof(), request.payload());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(ApiResponse.ok(result));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiResponse<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(ApiResponse.error(error.getStatusCode().value(), Objects.requireNonNullElse(error.getReason(), "请求无法完成")));
    }
}
