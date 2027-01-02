package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.dto.request.BulkJobRequest;
import com.sairo.be.domain.migration.dto.response.BulkJobItemsResponse;
import com.sairo.be.domain.migration.dto.response.BulkJobListResponse;
import com.sairo.be.domain.migration.dto.response.BulkJobPreviewResponse;
import com.sairo.be.domain.migration.dto.response.BulkJobResponse;
import com.sairo.be.domain.migration.service.BulkJobService;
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
@RequestMapping("/api/bulk-jobs")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "BULK", description = "매물 활성화·담당·카테고리와 고객 담당 일괄 작업")
public class BulkJobController {

  private final BulkJobService service;

  public BulkJobController(BulkJobService service) {
    this.service = service;
  }

  @Operation(
      summary = "일괄 작업 대상 미리 보기",
      description = "저장하지 않고 대상 수를 센다. PROPERTY_ACTIVATE는 막히는 사유별 건수를 함께 돌려준다.")
  @PostMapping("/preview")
  public BulkJobPreviewResponse preview(
      @RequestBody BulkJobRequest request, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.preview(principal, request);
  }

  @Operation(
      summary = "일괄 작업 시작",
      description =
          "selection은 IMPORT_BATCH(batchId), FILTER(property 또는 customer), ITEMS(최대 1,000건) 중 하나다."
              + " 서버가 한 건씩 처리하고 결과를 남긴다. 사무소에서 동시에 두 작업까지 진행하며 넘으면 429(RATE_LIMITED)다."
              + " Idempotency-Key를 보내면 같은 키의 재요청은 첫 응답을 돌려준다.")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public BulkJobResponse create(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody BulkJobRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.create(principal, idempotencyKey, request);
  }

  @Operation(summary = "일괄 작업 목록", description = "대표는 사무소 전체, 직원은 자기가 만든 작업만 최신순으로 본다.")
  @GetMapping
  public BulkJobListResponse list(
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal, PageQuery.of(page, size));
  }

  @Operation(summary = "일괄 작업 진행 상태")
  @GetMapping("/{jobId}")
  public BulkJobResponse get(
      @PathVariable Long jobId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.get(principal, jobId);
  }

  @Operation(
      summary = "일괄 작업 항목별 결과",
      description = "result(PENDING·SUCCEEDED·UNCHANGED·FAILED)로 거르고 nextCursor로 이어 읽는다.")
  @GetMapping("/{jobId}/items")
  public BulkJobItemsResponse items(
      @PathVariable Long jobId,
      @RequestParam(required = false) String result,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.items(principal, jobId, result, cursor, size);
  }

  @Operation(summary = "일괄 작업 취소", description = "이미 처리한 항목은 되돌리지 않는다. 끝난 작업은 409다.")
  @PostMapping("/{jobId}/cancel")
  public BulkJobResponse cancel(
      @PathVariable Long jobId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.cancel(principal, jobId);
  }

  @Operation(
      summary = "실패한 항목만 다시 시도",
      description = "실패했거나 처리하지 못한 항목만 최신 값 기준으로 다시 처리한다. 성공한 항목은 건드리지 않는다.")
  @PostMapping("/{jobId}/retry")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public BulkJobResponse retry(
      @PathVariable Long jobId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.retry(principal, jobId);
  }
}
