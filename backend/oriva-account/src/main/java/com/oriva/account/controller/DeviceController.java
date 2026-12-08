package com.oriva.account.controller;

import com.oriva.account.dto.BindPublicKeyRequest;
import com.oriva.account.entity.Device;
import com.oriva.account.service.DeviceService;
import com.oriva.common.ApiResponse;
import com.oriva.common.auth.RequireActiveDevice;
import com.oriva.common.auth.UserContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 设备管理接口（对应 04-技术实现/接口设计.md 2.2 + v2.8 公钥绑定）。
 */
@RestController
@RequestMapping("/api/v1/devices")
@RequiredArgsConstructor
public class DeviceController {

    private final DeviceService deviceService;

    @GetMapping
    public ApiResponse<List<Device>> list() {
        return ApiResponse.ok(deviceService.list(UserContext.userId()));
    }

    @RequireActiveDevice
    @PostMapping("/current/public-key")
    public ApiResponse<Void> bindCurrentPublicKey(@Valid @RequestBody BindPublicKeyRequest req) {
        deviceService.bindCurrentDevicePublicKey(UserContext.userId(), UserContext.deviceId(), req);
        return ApiResponse.ok();
    }

    @RequireActiveDevice
    @PutMapping("/{id}/primary")
    public ApiResponse<Void> setPrimary(@PathVariable Long id) {
        deviceService.setPrimary(UserContext.userId(), UserContext.deviceId(), id);
        return ApiResponse.ok();
    }

    @RequireActiveDevice
    @DeleteMapping("/{id}")
    public ApiResponse<Void> unbind(@PathVariable Long id) {
        deviceService.unbind(UserContext.userId(), UserContext.deviceId(), id);
        return ApiResponse.ok();
    }
}
