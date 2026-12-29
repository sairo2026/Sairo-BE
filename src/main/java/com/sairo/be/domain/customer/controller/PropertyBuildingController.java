package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.PropertyBuildingSliceResponse;
import com.sairo.be.domain.customer.dto.response.PropertyBuildingUnitsResponse;
import com.sairo.be.domain.customer.service.PropertyBuildingService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/property-buildings")
@Tag(name = "PROPERTY_BUILDING", description = "건물·동·호 묶음")
public class PropertyBuildingController {

  public record PropertyBuildingSliceRequest(
      @Schema(nullable = true) Integer size, @Schema(nullable = true) String cursor) {}

  public record PropertyBuildingUnitsRequest(
      @NotBlank @Size(max = 300) String address,
      @Schema(description = "비우면 전체, 빈 문자열이면 동을 알 수 없는 매물이다.", nullable = true) @Size(max = 10)
          String dong) {}

  private final PropertyBuildingService buildingService;

  public PropertyBuildingController(PropertyBuildingService buildingService) {
    this.buildingService = buildingService;
  }

  @Operation(
      summary = "주소로 묶은 건물 목록",
      description = "보관하지 않은 매물을 공백만 다른 주소끼리 묶는다. 숫자 사이의 공백은 구분한다.")
  @PostMapping("/slice")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<PropertyBuildingSliceResponse> slice(
      @RequestBody PropertyBuildingSliceRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(buildingService.buildings(principal, request.size(), request.cursor()));
  }

  @Operation(summary = "한 건물의 동·호 목록", description = "상세주소에서 동과 호를 읽어 번호순으로 준다.")
  @PostMapping("/units")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<PropertyBuildingUnitsResponse> units(
      @Valid @RequestBody PropertyBuildingUnitsRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(buildingService.units(principal, request.address(), request.dong()));
  }
}
