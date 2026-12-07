package com.oriva.app.setup;

import com.oriva.common.ErrorCode;
import com.oriva.common.auth.AuthInterceptor;
import com.oriva.common.auth.JwtUtil;
import com.oriva.common.auth.UserContext;
import com.oriva.common.web.ProtectedApiPreAuthFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InstanceIdentityTest {

    private static final String TEST_SECRET = "oriva-instance-identity-unit-secret-32b";

    private JdbcTemplate jdbc;
    private InstanceIdentityService service;
    private JwtUtil jwtUtil;
    private MockMvc mvc;
    private Map<String, Object> row;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        row = new HashMap<>();
        row.put("instance_id", "2c6f9664-1c46-4b9f-9710-cac1de5e389d");
        row.put("initialized", true);
        row.put("instance_label", "书房服务器");
        row.put("owner_user_id", 1L);

        when(jdbc.queryForMap(anyString())).thenAnswer(i -> new HashMap<>(row));
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(i -> {
            String sql = i.getArgument(0, String.class);
            if (sql.contains("relocation_public_key")) {
                row.put("relocation_public_key", i.getArgument(1));
                row.put("relocation_private_key", i.getArgument(2));
                return 1;
            }
            return 0;
        });

        service = new InstanceIdentityService(jdbc);
        jwtUtil = new JwtUtil(TEST_SECRET, 60L);
        mvc = MockMvcBuilders.standaloneSetup(new InstanceIdentityController(service))
                .addInterceptors(new AuthInterceptor(jwtUtil))
                .addFilters(new ProtectedApiPreAuthFilter(jwtUtil))
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void lazyGeneratesP256KeypairAndExposesPublicIdentityOnly() throws Exception {
        mvc.perform(get("/api/v1/instance/identity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        String ownerToken = jwtUtil.generate(1L, 10L);
        String body = mvc.perform(get("/api/v1/instance/identity")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.instanceId").value("2c6f9664-1c46-4b9f-9710-cac1de5e389d"))
                .andExpect(jsonPath("$.data.relocationPublicKey").isNotEmpty())
                .andReturn()
                .getResponse()
                .getContentAsString();

        String priv = (String) row.get("relocation_private_key");
        assertThat(priv).isNotBlank();
        assertThat(body).doesNotContain(priv, "relocationPrivateKey", "relocation_private_key");
    }

    @Test
    void ownerIssuesVerifiableP256ProofAndRejectsNonOwnerAndBadOrigins() throws Exception {
        String nonOwnerToken = jwtUtil.generate(2L, 20L);
        mvc.perform(post("/api/v1/instance/relocation-proof")
                        .header("Authorization", "Bearer " + nonOwnerToken)
                        .contentType("application/json")
                        .content("{\"targetOrigin\":\"https://new.example.com\"}"))
                .andExpect(status().isForbidden());

        row.put("initialized", false);
        String ownerToken = jwtUtil.generate(1L, 10L);
        mvc.perform(post("/api/v1/instance/relocation-proof")
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType("application/json")
                        .content("{\"targetOrigin\":\"https://new.example.com\"}"))
                .andExpect(status().isForbidden());

        row.put("initialized", true);
        for (String badOrigin : List.of(
                "",
                "http://public.example.com",
                "https://user" + ":pass@new.example.com",
                "https://new.example.com?q=1",
                "https://new.example.com#frag",
                "https://new.example.com/api/v1",
                "ftp://localhost")) {
            mvc.perform(post("/api/v1/instance/relocation-proof")
                            .header("Authorization", "Bearer " + ownerToken)
                            .contentType("application/json")
                            .content("{\"targetOrigin\":\"" + badOrigin + "\"}"))
                    .andExpect(status().isBadRequest());
        }

        Instant fixedNow = Instant.parse("2026-12-04T04:00:00Z");
        var issued = service.issueRelocationProof(1L, "https://New.Example.COM:443/", fixedNow);
        assertThat(issued.payload().protocolVersion()).isEqualTo(1);
        assertThat(issued.payload().canonicalOrigin()).isEqualTo("https://new.example.com");
        assertThat(issued.payload().instanceId()).isEqualTo("2c6f9664-1c46-4b9f-9710-cac1de5e389d");
        assertThat(issued.payload().nonce()).isNotBlank();
        assertThat(issued.payload().expiresAt()).isEqualTo("2026-12-04T04:15:00Z");

        // Verify with JCA ECDSA SHA256withECDSA using exported public key
        byte[] pubBytes = Base64.getDecoder().decode((String) row.get("relocation_public_key"));
        var pubKey = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(pubBytes));
        var sig = Signature.getInstance("SHA256withECDSA");
        sig.initVerify(pubKey);
        sig.update(InstanceIdentityService.canonicalSigningMessage(issued.payload()));
        assertThat(sig.verify(Base64.getDecoder().decode(issued.proof()))).isTrue();

        assertThat(service.verifyRelocationProof(issued.proof(), issued.payload(), fixedNow.plusSeconds(60)).valid()).isTrue();
        assertThat(service.verifyRelocationProof(issued.proof(), issued.payload(), fixedNow.plusSeconds(16 * 60)).valid()).isFalse();
        var tampered = new InstanceIdentityService.RelocationProofPayload(
                1, issued.payload().instanceId(), "https://evil.example.com",
                issued.payload().nonce(), issued.payload().issuedAt(), issued.payload().expiresAt());
        assertThat(service.verifyRelocationProof(issued.proof(), tampered, fixedNow.plusSeconds(60)).valid()).isFalse();
    }

    @Test
    void corruptedPartialOrMismatchedDbKeyPairFailsClosedWithoutOverwriting() throws Exception {
        // 1. Half-populated DB row (public present, private missing) must fail closed (never overwrite)
        row.put("relocation_public_key", "not-empty-but-partial");
        row.remove("relocation_private_key");
        assertThatThrownBy(() -> service.ensureIdentity())
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(row.get("relocation_public_key")).isEqualTo("not-empty-but-partial");

        // 2. Non-P256 curve (secp384r1) stored in DB must fail closed
        var gen384 = java.security.KeyPairGenerator.getInstance("EC");
        gen384.initialize(new java.security.spec.ECGenParameterSpec("secp384r1"));
        var pair384 = gen384.generateKeyPair();
        row.put("relocation_public_key", Base64.getEncoder().encodeToString(pair384.getPublic().getEncoded()));
        row.put("relocation_private_key", Base64.getEncoder().encodeToString(pair384.getPrivate().getEncoded()));
        assertThatThrownBy(() -> service.ensureIdentity())
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);

        // 3. Mismatched P-256 public/private keypair must fail closed
        var gen256 = java.security.KeyPairGenerator.getInstance("EC");
        gen256.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
        var kpA = gen256.generateKeyPair();
        var kpB = gen256.generateKeyPair();
        row.put("relocation_public_key", Base64.getEncoder().encodeToString(kpA.getPublic().getEncoded()));
        row.put("relocation_private_key", Base64.getEncoder().encodeToString(kpB.getPrivate().getEncoded()));
        assertThatThrownBy(() -> service.ensureIdentity())
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);

        // 4. Empty string paired with SQL NULL (e.g. ("", NULL) or (NULL, "")) must fail closed without overwriting!
        row.put("relocation_public_key", "");
        row.put("relocation_private_key", null);
        assertThatThrownBy(() -> service.ensureIdentity())
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(row.get("relocation_public_key")).isEqualTo("");
        assertThat(row.get("relocation_private_key")).isNull();

        row.put("relocation_public_key", null);
        row.put("relocation_private_key", "   ");
        assertThatThrownBy(() -> service.ensureIdentity())
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(row.get("relocation_public_key")).isNull();
        assertThat(row.get("relocation_private_key")).isEqualTo("   ");
    }

    @Test
    void identityChallengeSignsFreshNonceWithPrivateKeyAndRejectsInvalidNonces() throws Exception {
        String ownerToken = jwtUtil.generate(1L, 10L);
        String challengeNonce = "AbCdEf0123456789_-abcdef";
        String body = mvc.perform(get("/api/v1/instance/identity")
                        .param("nonce", challengeNonce)
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.challengeNonce").value(challengeNonce))
                .andExpect(jsonPath("$.data.challengeSignature").isNotEmpty())
                .andReturn()
                .getResponse()
                .getContentAsString();

        var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).get("data");
        String pubB64 = root.get("relocationPublicKey").asText();
        String sigB64 = root.get("challengeSignature").asText();
        byte[] pubBytes = Base64.getDecoder().decode(pubB64);
        var pubKey = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(pubBytes));
        var verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(pubKey);
        verifier.update(InstanceIdentityService.canonicalIdentityChallengeMessage(
                "2c6f9664-1c46-4b9f-9710-cac1de5e389d",
                challengeNonce,
                pubB64
        ));
        assertThat(verifier.verify(Base64.getDecoder().decode(sigB64))).isTrue();

        for (String badNonce : List.of("", "too-short", "bad nonce with space", "bad\nnewline-12345678")) {
            mvc.perform(get("/api/v1/instance/identity")
                            .param("nonce", badNonce)
                            .header("Authorization", "Bearer " + ownerToken))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void preAuthFilterRejectsAnonymousInstanceCalls() throws Exception {
        var filter = new ProtectedApiPreAuthFilter(jwtUtil);
        for (String path : List.of("/api/v1/instance/identity", "/api/v1/instance/relocation-proof")) {
            var req = new MockHttpServletRequest("GET", path);
            var res = new MockHttpServletResponse();
            filter.doFilter(req, res, (r, s) -> { throw new AssertionError("Should not reach servlet"); });
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getContentAsString()).contains("\"code\":" + ErrorCode.UNAUTHORIZED.getCode());
        }
    }
}
