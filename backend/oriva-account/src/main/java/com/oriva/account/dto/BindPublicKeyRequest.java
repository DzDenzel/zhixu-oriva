package com.oriva.account.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class BindPublicKeyRequest {

    @NotBlank(message = "设备公钥不能为空")
    private String devicePublicKey;

    @NotBlank(message = "挑战标识不能为空")
    private String challengeId;

    @NotBlank(message = "设备签名不能为空")
    private String deviceSignature;
}
