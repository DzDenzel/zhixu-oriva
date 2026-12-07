package com.oriva.schedule.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

@Data @Builder
public class ScheduleResponse {
    private Long id;
    private String clientId; private Long userId; private String title;
    private LocalDate startDate; private LocalTime startTime;
    private LocalDate endDate; private LocalTime endTime;
    private Boolean allDay; private String location; private Double locationLat; private Double locationLon; private String note;
    private Integer remindAdvanceMin; private String repeatRule;
    private Long linkedPlanId; private String tzId; private Integer status;
    private Long version;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private LocalDateTime deletedAt;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private LocalDateTime purgeAt;
    private LocalDateTime createdAt; private LocalDateTime updatedAt;
}
