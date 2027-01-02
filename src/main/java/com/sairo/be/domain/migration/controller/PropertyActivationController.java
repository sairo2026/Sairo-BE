package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.dto.request.PropertyActivationRequest;
import com.sairo.be.domain.migration.dto.response.PropertyActivationPages;
import com.sairo.be.domain.migration.dto.response.PropertyActivationResponse;
import com.sairo.be.domain.migration.service.PropertyActivationService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/property-activations")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "PROPERTY_ACTIVATION", description = "가져온 매물과 초안의 활성 등록을 서버가 이어서 처리")
public class PropertyActivationController {

  private final PropertyActivationService service;

  public PropertyActivationController(PropertyActivationService service) {
    this.service = service;
  }

  @Operation(summary = "활성 등록 미리 보기", description = "저장하지 않고 초안 수와 막히는 사유, 빈 담당자에 채울 사람을 돌려준다.")
  @PostMapping("/preview")
  public PropertyActivationPages.Preview preview(
      @RequestBody PropertyActivationRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.preview(principal, request);
  }

  @Operation(
      summary = "활성 등록 시작",
      description =
          "한 번 부르면 서버가 끝까지 처리한다. 같은 묶음이나 파일의 작업이 진행 중이면 그 작업을 돌려준다."
              + " 아직 가져오는 중이면 끝나는 파일부터 이어서 처리한다.")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public PropertyActivationResponse create(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody PropertyActivationRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.create(principal, idempotencyKey, request);
  }

  @Operation(summary = "활성 등록 작업 목록", description = "최신순이다. 묶음이나 파일로 거를 수 있다.")
  @GetMapping
  public PropertyActivationPages.Activations list(
      @RequestParam(required = false) Long sessionId,
      @RequestParam(required = false) Long batchId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal, sessionId, batchId, PageQuery.of(page, size));
  }

  @Operation(summary = "활성 등록 진행 상태")
  @GetMapping("/{activationId}")
  public PropertyActivationResponse get(
      @PathVariable long activationId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.get(principal, activationId);
  }

  @Operation(summary = "활성 등록의 파일별 진행")
  @GetMapping("/{activationId}/files")
  public PropertyActivationPages.Files files(
      @PathVariable long activationId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.files(principal, activationId, PageQuery.of(page, size));
  }

  @Operation(summary = "활성 등록의 매물별 결과", description = "결과, 사유, 파일로 거르고 nextCursor로 이어 읽는다.")
  @GetMapping("/{activationId}/items")
  public PropertyActivationPages.Items items(
      @PathVariable long activationId,
      @RequestParam(required = false) String result,
      @RequestParam(required = false) String reason,
      @RequestParam(required = false) Long batchId,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.items(principal, activationId, result, reason, batchId, cursor, size);
  }

  @Operation(summary = "활성 등록 취소", description = "이미 활성화한 매물은 그대로 둔다. 끝난 작업은 409다.")
  @PostMapping("/{activationId}/cancel")
  public PropertyActivationResponse cancel(
      @PathVariable long activationId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.cancel(principal, activationId);
  }

  @Operation(
      summary = "활성 등록 되돌리기",
      description = "그 작업이 활성화한 매물을 초안으로 되돌리는 작업을 만든다. 그 뒤로 손댄 매물은 되돌리지 않고 사유를 남긴다.")
  @PostMapping("/{activationId}/undo")
  @ResponseStatus(HttpStatus.CREATED)
  public PropertyActivationResponse undo(
      @PathVariable long activationId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.undo(principal, activationId);
  }
}
