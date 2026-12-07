package com.oriva.account.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

@Data
public class ApprovalDecisionRequest {

    @NotBlank(message = "审批决定不能为空")
    @Pattern(regexp = "APPROVE|DENY")
    private String decision;

    @NotBlank
    private String decisionNonce;

    private String verificationCode;
}
