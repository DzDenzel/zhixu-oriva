package com.oriva.account.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class FallbackSendCodeRequest {

    @NotBlank(message = "兜底方式不能为空")
    private String method;
}
