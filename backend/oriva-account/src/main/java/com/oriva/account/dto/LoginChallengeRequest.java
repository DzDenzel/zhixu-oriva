package com.oriva.account.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class LoginChallengeRequest {

    @NotBlank(message = "设备标识不能为空")
    @Size(max = 100)
    private String deviceUid;
}
