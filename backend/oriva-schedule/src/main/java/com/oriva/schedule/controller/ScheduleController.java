package com.oriva.schedule.controller;

import com.oriva.common.ApiResponse;
import com.oriva.common.auth.UserContext;
import com.oriva.schedule.dto.ScheduleResponse;
import com.oriva.schedule.dto.ScheduleUpsertRequest;
import com.oriva.schedule.service.ScheduleService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController @RequestMapping("/api/v1/schedules") @RequiredArgsConstructor
public class ScheduleController {
    private final ScheduleService service;
    @GetMapping public ApiResponse<List<ScheduleResponse>> list(){return ApiResponse.ok(service.list(UserContext.userId()));}
    @PostMapping public ApiResponse<ScheduleResponse> create(@Valid @RequestBody ScheduleUpsertRequest req){return ApiResponse.ok(service.create(UserContext.userId(),req));}
    @PutMapping("/{id}") public ApiResponse<ScheduleResponse> update(@PathVariable Long id,@RequestParam Long baseVersion,@Valid @RequestBody ScheduleUpsertRequest req){return ApiResponse.ok(service.update(UserContext.userId(),id,baseVersion,req));}
    @DeleteMapping("/{id}") public ApiResponse<Void> delete(@PathVariable Long id,@RequestParam(required=false) Long baseVersion){service.delete(UserContext.userId(),id,baseVersion);return ApiResponse.ok();}
}
