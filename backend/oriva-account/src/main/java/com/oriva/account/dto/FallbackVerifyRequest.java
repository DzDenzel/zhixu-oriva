package com.oriva.account.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

@Data
public class FallbackVerifyRequest {

    @NotBlank(message = "兜底方式不能为空")
    private String method;

    @NotBlank(message = "验证码格式错误")
    @Pattern(regexp = "[0-9]{6}", message = "验证码格式错误")
    private String code;
}
