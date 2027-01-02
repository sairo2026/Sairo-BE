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
    boolean propertyBuildingName,
    boolean taskDetail,
    @Schema(description = "삭제 전 안내 조회 제공 여부. true일 때의 404는 없는 기록이다") boolean deletionEffects,
    @Schema(description = "고객 목록과 상세의 lastContactAt, nextContactOn") boolean contactDates,
    @Schema(description = "홈의 recontact 묶음") boolean homeRecontact,
    @Schema(description = "업무 종류 SITE_VISIT") boolean siteVisitTask,
    @Schema(description = "업무의 importance와 중요도 정렬") boolean taskImportance,
    @Schema(
            description =
                "항목별 전후 값을 주는 수정 이력. 대표 전용 GET /api/work/edits/{targetType}/{targetId}는 이 값과"
                    + " 관계없이 제공한다")
        boolean changeHistory,
    @Schema(description = "휴가 위임(mode=LEAVE)과 돌려받기") boolean workDelegation,
    @Schema(
            description =
                "업무 등록(POST /api/tasks)을 같은 Idempotency-Key로 자동 재전송해도 되는지. false면 재전송하지 않는다")
        boolean taskCreateRetry,
    @Schema(
            description =
                "소속공인중개사가 담당하거나 공유받은 고객·매물만 고치게 하는지. false면 사무소의 모든 고객·매물을 고칠 수 있다."
                    + " 중개보조원은 이 값과 관계없이 고칠 수 없다")
        boolean assignedEditOnly,
    @Schema(
            allowableValues = {"ALL", "ASSIGNED_AND_SHARED"},
            description = "지금 로그인한 사람에게 적용되는 기록 범위. 대표는 항상 ALL")
        String myRecordScope) {}
