package com.oriva.account.dto;

public record FallbackSendResult(
        String maskedTarget,
        int cooldownSec
) {
}
