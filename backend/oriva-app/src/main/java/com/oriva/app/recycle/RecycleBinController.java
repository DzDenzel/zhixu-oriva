package com.oriva.app.recycle;

import com.oriva.common.ApiResponse;
import com.oriva.common.auth.UserContext;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 统一回收站 REST 端点（§3.3 item 2）。
 */
@RestController
@RequestMapping("/api/v1/recycle-bin")
public class RecycleBinController {

    private final RecycleBinService recycleBinService;

    public RecycleBinController(RecycleBinService recycleBinService) {
        this.recycleBinService = recycleBinService;
    }

    @GetMapping
    public ApiResponse<RecycleBinService.RecycleBinView> list() {
        return ApiResponse.ok(recycleBinService.listAndPurgeExpired(UserContext.userId()));
    }

    @PostMapping("/{kind}/{id}/restore")
    public ApiResponse<Object> restore(
            @PathVariable String kind,
            @PathVariable Long id,
            @RequestParam(required = false) Long baseVersion) {
        return ApiResponse.ok(recycleBinService.restore(UserContext.userId(), kind, id, baseVersion));
    }

    @DeleteMapping("/{kind}/{id}")
    public ApiResponse<Void> purgeOne(
            @PathVariable String kind,
            @PathVariable Long id,
            @RequestParam(required = false) Long baseVersion) {
        recycleBinService.purgeOne(UserContext.userId(), kind, id, baseVersion);
        return ApiResponse.ok();
    }

    @DeleteMapping
    public ApiResponse<Map<String, Integer>> emptyAll() {
        return ApiResponse.ok(recycleBinService.emptyAll(UserContext.userId()));
    }
}
