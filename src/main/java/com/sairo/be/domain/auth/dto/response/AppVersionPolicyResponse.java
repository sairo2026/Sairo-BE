package com.sairo.be.domain.auth.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "모바일 앱 빌드의 지원 상태")
public record AppVersionPolicyResponse(
    @Schema(description = "SUPPORTED, UPDATE_RECOMMENDED, UPDATE_REQUIRED 중 하나") String status,
    @Schema(description = "이 빌드 번호 미만은 사용할 수 없다. 정책이 없으면 0") int minSupportedBuild,
    @Schema(description = "이 빌드 번호 미만이면 업데이트를 권한다. 최소 지원 빌드 이상이다") int recommendedBuild,
    @Schema(description = "업데이트 안내 문구. 업데이트가 필요하거나 권장될 때만 내려간다", nullable = true) String message,
    @Schema(description = "스토어 주소(https). 설정되지 않았으면 null", nullable = true) String storeUrl) {}
