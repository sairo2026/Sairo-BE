package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.dto.request.RelationRecoveryRequest;
import com.sairo.be.domain.migration.service.ImportRelationService;
import com.sairo.be.domain.migration.service.ImportRelationService.RelationPreview;
import com.sairo.be.domain.migration.service.ImportRelationService.RelationResult;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/import-relations")
@Tag(name = "MIGRATION", description = "반입한 매물과 고객의 소유·점유 관계 확인")
public class ImportRelationController {
  private final ImportRelationService service;

  public ImportRelationController(ImportRelationService service) {
    this.service = service;
  }

  @Operation(
      summary = "대표가 소유·점유 대조표 한 건 미리보기",
      description =
          "기본 비활성. 같은 출처로 가져온 활성 매물과 고객만 원본 번호로 조회한다. 이름·연락처·과거 확인자는 받지 않는다. 결과가 READY일 때만 새 관계를 만들"
              + " 수 있다. ALREADY_PRESENT는 기존 관계다.",
      requestBody =
          @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = RelationRecoveryRequest.class))))
  @PostMapping("/preview")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @RequiresAccess(AccessPermission.OWNER)
  public RelationPreview preview(
      @RequestBody JsonNode body, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.preview(principal, body);
  }

  @Operation(
      summary = "대표가 직접 확인한 소유·점유 관계 한 건 복원",
      description =
          "같은 대표의 24시간 이내 미리보기 번호, 원본 행, confirm=true와 If-Match에 미리 본 customerVersion이 필요하다. 매물·고객이"
              + " 변경되면 다시 미리 본다. 동일 요청의 재전송은 원래 결과를 반환한다. 기간이 겹치는 기존 관계는 덮어쓰지 않는다.",
      requestBody =
          @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(implementation = RelationRecoveryRequest.Confirmation.class))))
  @PostMapping("/confirm")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @RequiresAccess(AccessPermission.OWNER)
  public RelationResult confirm(
      @RequestBody JsonNode body,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.confirm(principal, body, ifMatch);
  }
}
