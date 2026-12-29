package com.sairo.be.domain.task.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "이 서버가 제공하는 업무 기능. 실제 권한은 요청마다 다시 검사한다.")
public record WorkFeaturesResponse(
    boolean quickRecords,
    boolean calendarRange,
    boolean customerTimeline,
    boolean homeOverview,
    boolean viewPreferences,
    boolean listFilters,
    boolean handoverPreview,
    boolean openTasks,
    boolean inquiryStatus,
    boolean recordScope,
    boolean unclassifiedProperty,
    boolean contactDetails,
    boolean recommendationReasons,
    boolean propertyFieldSearch,
    boolean coverPhoto,
    boolean matchExclusion,
    boolean propertyBuildingName) {}
