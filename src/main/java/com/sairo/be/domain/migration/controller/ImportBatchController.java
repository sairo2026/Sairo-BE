package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.dto.request.GoogleSheetImportRequest;
import com.sairo.be.domain.migration.dto.request.ImportContractEndDatesRequest;
import com.sairo.be.domain.migration.dto.request.ImportSheetFileRequest;
import com.sairo.be.domain.migration.dto.response.GoogleSheetImportResponse;
import com.sairo.be.domain.migration.dto.response.ImportBatchDetailResponse;
import com.sairo.be.domain.migration.dto.response.ImportBatchListResponse;
import com.sairo.be.domain.migration.dto.response.ImportBatchStatusResponse;
import com.sairo.be.domain.migration.dto.response.ImportCancelResponse;
import com.sairo.be.domain.migration.dto.response.ImportContractEndDatesResponse;
import com.sairo.be.domain.migration.dto.response.ImportExecuteResponse;
import com.sairo.be.domain.migration.dto.response.ImportMappingConfirmResponse;
import com.sairo.be.domain.migration.dto.response.ImportMappingSuggestionResponse;
import com.sairo.be.domain.migration.dto.response.ImportPreservationResponse;
import com.sairo.be.domain.migration.dto.response.ImportPreviewResponse;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse;
import com.sairo.be.domain.migration.dto.response.ImportRowResultsResponse;
import com.sairo.be.domain.migration.service.GoogleSheetImportService;
import com.sairo.be.domain.migration.service.ImportCancelService;
import com.sairo.be.domain.migration.service.ImportExecutionService;
import com.sairo.be.domain.migration.service.ImportMappingService;
import com.sairo.be.domain.migration.service.ImportPermissions;
import com.sairo.be.domain.migration.service.ImportPreservationService;
import com.sairo.be.domain.migration.service.ImportPreviewService;
import com.sairo.be.domain.migration.service.ImportQueryService;
import com.sairo.be.domain.migration.service.ImportReconciliationService;
import com.sairo.be.domain.migration.service.ImportRowResultService;
import com.sairo.be.domain.migration.service.ImportUploadService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/import-batches")
@Tag(name = "IMPORT", description = "데이터 이전 업로드·매핑·미리보기·실행·취소")
public class ImportBatchController {

  private final ImportPermissions permissions;
  private final ImportUploadService uploadService;
  private final ImportMappingService mappingService;
  private final ImportPreservationService preservationService;
  private final ImportPreviewService previewService;
  private final ImportExecutionService executionService;
  private final ImportCancelService cancelService;
  private final ImportQueryService queryService;
  private final ImportRowResultService rowResultService;
  private final ImportReconciliationService reconciliationService;
  private final GoogleSheetImportService googleSheetService;

  public ImportBatchController(
      ImportPermissions permissions,
      ImportUploadService uploadService,
      ImportMappingService mappingService,
      ImportPreservationService preservationService,
      ImportPreviewService previewService,
      ImportExecutionService executionService,
      ImportCancelService cancelService,
      ImportQueryService queryService,
      ImportRowResultService rowResultService,
      ImportReconciliationService reconciliationService,
      GoogleSheetImportService googleSheetService) {
    this.googleSheetService = googleSheetService;
    this.permissions = permissions;
    this.uploadService = uploadService;
    this.mappingService = mappingService;
    this.preservationService = preservationService;
    this.previewService = previewService;
    this.executionService = executionService;
    this.cancelService = cancelService;
    this.queryService = queryService;
    this.rowResultService = rowResultService;
    this.reconciliationService = reconciliationService;
  }

  @Operation(
      summary = "이전 파일 업로드",
      description =
          "XLS·XLSX·CSV, 최대 20MB, 시트 50개, 시트당 1만 행·100열, 셀당 32,767자. 수식·매크로·외부 링크는 실행하지 않고 저장된 값만"
              + " 읽는다. 선택 Idempotency-Key(UUID v4)로 24시간 동안 동일 접수의 현재 상태를 확인할 수 있다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @RequiresAccess(AccessPermission.STAFF)
  public ImportBatchStatusResponse upload(
      @RequestPart(value = "file", required = false) MultipartFile file,
      @RequestParam(required = false) String targetType,
      @RequestParam(required = false) Long sessionId,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return uploadService.upload(principal, file, targetType, sessionId, idempotencyKey);
  }

  @Operation(
      summary = "구글 시트에서 바로 가져오기",
      description =
          "직원이 구글 선택 창에서 고른 시트 하나를 XLSX로 한 번 읽어 파일 업로드와 같은 이전 건을 만든다. 토큰은 저장하지 않고 끝나면 구글에 철회를"
              + " 요청한다. 원본 시트에는 쓰지 않는다. 기능이 꺼져 있으면 404다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping("/google-sheets")
  @RequiresAccess(AccessPermission.STAFF)
  public GoogleSheetImportResponse importGoogleSheet(
      @RequestBody GoogleSheetImportRequest request,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return googleSheetService.receive(principal, request, idempotencyKey);
  }

  @Operation(
      summary = "이전 실행 이력과 이번 달 잔여 횟수",
      description =
          "page와 size를 모두 생략하면 최근 100건을 최신순으로 돌려준다. page 또는 size(25, 50, 100)를 보내면 최신순으로 쪽을 나눠 돌려주고"
              + " page, size, totalElements, hasNext 필드가 더해진다. 하나만 보내면 나머지는 page 0, size 25다.")
  @GetMapping
  @RequiresAccess(AccessPermission.STAFF)
  public ImportBatchListResponse list(
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return checked(
        principal,
        null,
        page == null && size == null
            ? queryService.list(principal)
            : queryService.list(principal, PageQuery.of(page, size)));
  }

  @Operation(summary = "이전 실행 단위 상세", description = "진행 상태, 건수, 실패 사유, 취소 결과, 시트 목록을 돌려준다.")
  @GetMapping("/{batchId}")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportBatchDetailResponse detail(
      @PathVariable Long batchId, @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return checked(principal, batchId, queryService.detail(principal, batchId));
  }

  @Operation(
      summary = "이전 대상 시트 변경",
      description = "UPLOADED·MAPPING·PREVIEW에서만 가능하다. If-Match에 현재 version을 보낸다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PutMapping("/{batchId}/sheet")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportBatchStatusResponse selectSheet(
      @PathVariable Long batchId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return uploadService.selectSheet(principal, batchId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(
      summary = "받은 파일의 다른 시트를 이어서 가져오기",
      description =
          "파일을 다시 올리지 않고 고른 시트로 이전 건을 하나 더 만든다. 시트마다 종류를 따로 정한다. 묶음에 든 파일이면 같은 묶음에"
              + " 들어간다. 여러 시트는 한 번에 하나씩 부른다. 기능이 꺼져 있으면 404다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping("/{batchId}/sheet-files")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportBatchStatusResponse addSheet(
      @PathVariable Long batchId,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody ImportSheetFileRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return uploadService.addSheet(principal, batchId, request, idempotencyKey);
  }

  @Operation(summary = "AI 헤더 매핑 제안 조회", description = "규칙 기반 제안이며 참고용이다.")
  @GetMapping("/{batchId}/mapping-suggestion")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportMappingSuggestionResponse mappingSuggestion(
      @PathVariable Long batchId, @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return checked(principal, batchId, mappingService.suggestion(principal, batchId));
  }

  @Operation(
      summary = "원본 열별 처리 결과 대사",
      description = "열마다 표준 항목·추가 정보 보존·제외 중 어디로 갔는지와 값이 있는 줄 수·보존된 줄 수를 돌려준다.")
  @GetMapping("/{batchId}/preservation")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportPreservationResponse preservation(
      @PathVariable Long batchId, @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return checked(principal, batchId, preservationService.report(principal, batchId));
  }

  @Operation(
      summary = "원본과 저장 결과 대사",
      description = "줄 수와 저장한 기록 수를 맞춰 본다. 계약은 거래유형별 금액 합계와 고객 연결 수도 돌려준다.")
  @GetMapping("/{batchId}/reconciliation")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportReconciliationResponse reconciliation(
      @PathVariable Long batchId, @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return checked(principal, batchId, reconciliationService.report(principal, batchId));
  }

  @Operation(summary = "매핑 확정", description = "확정할 때마다 새 매핑 버전이 쌓인다. If-Match에 현재 version을 보낸다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PutMapping("/{batchId}/mapping")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportMappingConfirmResponse confirmMapping(
      @PathVariable Long batchId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return mappingService.confirm(principal, batchId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(
      summary = "미리보기",
      description =
          "어떤 데이터도 생성하지 않는다. size는 25·50·100이다. 같은 배치·매핑의 계산 결과는 서버에서"
              + " 60초 동안 다시 쓰며, 서버가 다른 미리보기를 계산하느라 차례가 오지 않으면"
              + " Retry-After와 함께 429를 준다.")
  @GetMapping("/{batchId}/preview")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportPreviewResponse preview(
      @PathVariable Long batchId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return previewService.preview(principal, batchId, page, size);
  }

  @Operation(summary = "이전 실행", description = "신규 생성과 기존 연결만 지원한다. 비동기로 처리되며 If-Match는 보내면 검사한다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping("/{batchId}/execute")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportExecuteResponse execute(
      @PathVariable Long batchId,
      @RequestParam(required = false) Long managingMembershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return executionService.execute(
        principal, batchId, optionalVersion(ifMatch), managingMembershipId);
  }

  @Operation(
      summary = "이전 취소",
      description = "완료 후 24시간 이내에만 가능하다. 외부연결·후속수정·법정보존 서류가 생긴 항목은 제외한다.")
  @PostMapping("/{batchId}/cancel")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportCancelResponse cancel(
      @PathVariable Long batchId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return cancelService.cancel(principal, batchId, optionalVersion(ifMatch));
  }

  @Operation(summary = "실패한 줄만 다시 처리", description = "같은 실행 묶음 안에서 처리하며 월 실행 횟수를 쓰지 않는다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping("/{batchId}/retry-failed")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportExecuteResponse retryFailed(
      @PathVariable Long batchId,
      @RequestParam(required = false) Long managingMembershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return executionService.retryFailed(
        principal, batchId, optionalVersion(ifMatch), managingMembershipId);
  }

  @Operation(
      summary = "실행 중인 가져오기 멈추기",
      description = "저장한 줄은 그대로 두고 나머지를 처리하지 않는다. 뒤에 실패한 줄 다시 처리나 취소를 할 수 있다.")
  @PostMapping("/{batchId}/stop")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportExecuteResponse stop(
      @PathVariable Long batchId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return executionService.stop(principal, batchId, optionalVersion(ifMatch));
  }

  @Operation(
      summary = "줄별 이전 결과",
      description =
          "성공, 실패, 제외한 줄을 줄 번호 순으로 돌려준다. outcome으로 SUCCEEDED, FAILED, SKIPPED를 고른다."
              + " 실패한 줄에는 원인과 고치는 방법, 앱에서 고칠 수 있는 항목이 들어 있다.")
  @GetMapping("/{batchId}/rows")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportRowResultsResponse rows(
      @PathVariable Long batchId,
      @RequestParam(required = false) String outcome,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return rowResultService.list(principal, batchId, outcome, page, size);
  }

  @Operation(
      summary = "실패한 줄 고치기",
      description = "완료되거나 실패로 끝난 묶음의 실패한 줄에 고친 값을 저장한다. 저장만 하며 이어서 실패한 줄만 다시 처리를 호출해야 반영된다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PutMapping("/{batchId}/rows/{rowNumber}/correction")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportRowResultsResponse.Row correctRow(
      @PathVariable Long batchId,
      @PathVariable int rowNumber,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return rowResultService.correct(principal, batchId, rowNumber, body);
  }

  @Operation(
      summary = "만기일을 계약 종료일로 쓰기",
      description =
          "직원이 고른 실패한 줄에 임대는 만기일, 매매는 잔금일을 실제 종료일로 적어 둔다. 저장만 하며 이어서 실패한 줄만 다시" + " 처리를 호출해야 반영된다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping("/{batchId}/rows/contract-end-dates")
  @RequiresAccess(AccessPermission.STAFF)
  public ImportContractEndDatesResponse useTermAsEndDate(
      @PathVariable Long batchId,
      @RequestBody ImportContractEndDatesRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return rowResultService.useTermAsEndDate(principal, batchId, request);
  }

  @Operation(
      summary = "실패한 줄 내려받기",
      description =
          "기본은 행 번호·실패 원인·고치는 방법이 있는 확인용 CSV."
              + " retry=true는 보조 열 없이 원본 열만 담은 재업로드용 CSV다. 민감 정보는 동일하게 가린다.")
  @GetMapping("/{batchId}/failed-rows.csv")
  @RequiresAccess(AccessPermission.STAFF)
  public ResponseEntity<byte[]> failedRowsCsv(
      @PathVariable Long batchId,
      @RequestParam(defaultValue = "false") boolean retry,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    return ResponseEntity.ok()
        .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(retry ? "이전_재업로드.csv" : "이전_실패한_줄.csv", StandardCharsets.UTF_8)
                .build()
                .toString())
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(rowResultService.failedRowsCsv(principal, batchId, retry));
  }

  // 조회 서비스의 읽기 전용 스냅샷이 끝난 뒤 최신 소속과 권한을 확인한다.
  private <T> T checked(StaffPrincipal principal, Long batchId, T result) {
    permissions.require(principal, batchId);
    return result;
  }

  private static Long optionalVersion(String ifMatch) {
    return ifMatch == null ? null : IfMatchVersion.parse(ifMatch);
  }
}
