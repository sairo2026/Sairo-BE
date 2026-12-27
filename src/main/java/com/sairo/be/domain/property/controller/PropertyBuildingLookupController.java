package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.dto.request.BuildingLookupRequests;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Candidates;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Register;
import com.sairo.be.domain.property.dto.response.BuildingLookup.UnitAreas;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Units;
import com.sairo.be.domain.property.service.PropertyBuildingLookupService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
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
@RequestMapping("/api/addresses/buildings")
public class PropertyBuildingLookupController {

  private final PropertyBuildingLookupService service;

  public PropertyBuildingLookupController(PropertyBuildingLookupService service) {
    this.service = service;
  }

  @Operation(
      summary = "공식 자료로 건물 후보 조회",
      description =
          "검색어는 본문으로만 보내며 조회값은 source=OFFICIAL로 표시된다. 저장하지 않는다."
              + " 공식 원본 10건씩 조회한다. 중복 제거 후 10건보다 적어도 hasNext가 참이면 page를 1 늘려 조회한다.")
  @RequiresAccess(AccessPermission.STAFF)
  @PostMapping("/search")
  public ResponseEntity<Candidates> search(
      @Valid @RequestBody BuildingLookupRequests.Search body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return noStore(service.search(principal, body.query(), body.page() == null ? 0 : body.page()));
  }

  @Operation(summary = "건축물대장 표제부로 건물(동) 목록과 면적 조회", description = "조회만 하며 저장하지 않는다.")
  @RequiresAccess(AccessPermission.STAFF)
  @PostMapping("/register")
  public ResponseEntity<Register> register(
      @Valid @RequestBody BuildingLookupRequests.Register body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return noStore(service.register(principal, body.buildingKey()));
  }

  @Operation(summary = "건축물대장 전유부로 동·호 목록 조회", description = "조회만 하며 저장하지 않는다.")
  @RequiresAccess(AccessPermission.STAFF)
  @PostMapping("/units")
  public ResponseEntity<Units> units(
      @Valid @RequestBody BuildingLookupRequests.Units body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return noStore(service.units(principal, body.buildingKey(), body.dongName()));
  }

  @Operation(
      summary = "건축물대장 전유공용면적으로 호실 면적 조회",
      description = "㎡와 평을 함께 돌려준다. 공식 자료에 없는 값은 null과 사유로 돌려주며 저장하지 않는다.")
  @RequiresAccess(AccessPermission.STAFF)
  @PostMapping("/unit-area")
  public ResponseEntity<UnitAreas> unitArea(
      @Valid @RequestBody BuildingLookupRequests.UnitArea body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return noStore(
        service.unitArea(
            principal, body.buildingKey(), body.dongName(), body.unitName(), body.buildingName()));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
