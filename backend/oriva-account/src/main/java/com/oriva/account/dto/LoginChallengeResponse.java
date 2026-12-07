package com.oriva.account.dto;

public record LoginChallengeResponse(
        String challengeId,
        String challengeNonce,
        long expiresInSec
) {
}
