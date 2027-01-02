package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.dto.request.ImportSessionRequests;
import com.sairo.be.domain.migration.dto.response.ImportSessionListResponse;
import com.sairo.be.domain.migration.dto.response.ImportSessionMappingResponse;
import com.sairo.be.domain.migration.dto.response.ImportSessionNeedsCheckResponse;
import com.sairo.be.domain.migration.dto.response.ImportSessionResponse;
import com.sairo.be.domain.migration.service.ImportPermissions;
import com.sairo.be.domain.migration.service.ImportSessionService;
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
import org.springframework.web.bind.annotation.DeleteMapping;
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
@RequestMapping("/api/import-sessions")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "IMPORT", description = "데이터 이전 업로드·매핑·미리보기·실행·취소")
public class ImportSessionController {

  private final ImportPermissions permissions;
  private final ImportSessionService service;

  public ImportSessionController(ImportPermissions permissions, ImportSessionService service) {
    this.permissions = permissions;
    this.service = service;
  }

  @Operation(summary = "가져오기 묶음 만들기", description = "파일은 POST /api/import-batches?sessionId=로 올린다.")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public ImportSessionResponse create(
      @RequestBody(required = false) ImportSessionRequests.Create request,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.create(principal, request == null ? null : request.name(), idempotencyKey);
  }

  @Operation(summary = "가져오기 묶음 목록", description = "대표는 사무소 전체, 직원은 자기가 만든 묶음만 최신순으로 본다.")
  @GetMapping
  public ImportSessionListResponse list(
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.list(principal, PageQuery.of(page, size));
  }

  @Operation(
      summary = "가져오기 묶음과 파일별 상태",
      description = "파일은 번호순으로 200개까지 준다. nextFileAfter가 오면 fileAfter로 보내 다음 파일을 읽는다.")
  @GetMapping("/{sessionId}")
  public ImportSessionResponse get(
      @PathVariable Long sessionId,
      @RequestParam(required = false) Long fileAfter,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.get(principal, sessionId, fileAfter);
  }

  @Operation(
      summary = "가져오기 묶음에서 확인이 필요한 줄 수",
      description =
          "한 번에 파일 50개까지 세고 확인할 줄이 있는 파일만 준다. nextFileAfter가 없을 때까지 읽어 더하면 묶음 전체의 합계다."
              + " 진행 상태를 되풀이해 묻는 데 쓰지 말고 실행이 끝난 뒤 부른다.")
  @GetMapping("/{sessionId}/needs-check")
  public ImportSessionNeedsCheckResponse needsCheck(
      @PathVariable Long sessionId,
      @RequestParam(required = false) Long fileAfter,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.needsCheck(principal, sessionId, fileAfter);
  }

  @Operation(summary = "실행 전 파일을 묶음에서 빼기", description = "올린 이전 건은 이전 목록에 남는다.")
  @DeleteMapping("/{sessionId}/files/{batchId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void removeFile(
      @PathVariable Long sessionId,
      @PathVariable Long batchId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, batchId);
    service.removeFile(principal, sessionId, batchId);
  }

  @Operation(
      summary = "한 파일의 열 연결을 나머지 파일에 적용",
      description = "유형과 머리글이 같고 아직 실행하지 않은 파일에만 적용한다. 건너뛴 파일은 이유를 돌려준다.")
  @PostMapping("/{sessionId}/mapping")
  public ImportSessionMappingResponse applyMapping(
      @PathVariable Long sessionId,
      @RequestBody ImportSessionRequests.Mapping request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, request.batchId());
    return service.applyMapping(principal, sessionId, request.batchId());
  }

  @Operation(
      summary = "묶음 차례대로 실행",
      description =
          "files로 보낸 파일만 고객, 매물, 계약 순서로 하나씩 실행한다. 하나라도 버전이 다르거나 실행할 수 없으면"
              + " 아무것도 실행하지 않고 409와 changedFiles를 돌려준다. 사무소 동시 실행은 2건까지다.")
  @PostMapping("/{sessionId}/execute")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public ImportSessionResponse execute(
      @PathVariable Long sessionId,
      @RequestBody(required = false) ImportSessionRequests.Execute request,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.execute(
        principal,
        sessionId,
        request == null ? null : request.managingMembershipId(),
        request == null ? null : request.files(),
        idempotencyKey);
  }

  @Operation(
      summary = "도는 중인 실행에 파일 더하기",
      description =
          "그사이 준비를 마친 파일을 지금 실행의 아직 시작하지 않은 차례에 고객, 매물, 계약 순서로 넣는다."
              + " 실행을 누른 사람만 할 수 있다. 실행이 끝났거나 파일이 바뀌었으면 아무것도 더하지 않고 409로 답한다.")
  @PostMapping("/{sessionId}/run-files")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public ImportSessionResponse addToRun(
      @PathVariable Long sessionId,
      @RequestBody(required = false) ImportSessionRequests.AddToRun request,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.addToRun(
        principal,
        sessionId,
        request == null ? null : request.runGeneration(),
        request == null ? null : request.files(),
        idempotencyKey);
  }

  @Operation(
      summary = "묶음에서 실패한 줄만 다시 처리",
      description = "files로 보낸 파일만 다시 처리한다. 성공했거나 중복으로 건너뛴 줄은 다시 처리하지 않는다.")
  @PostMapping("/{sessionId}/retry-failed")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public ImportSessionResponse retryFailed(
      @PathVariable Long sessionId,
      @RequestBody(required = false) ImportSessionRequests.Retry request,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.retryFailed(
        principal, sessionId, request == null ? null : request.files(), idempotencyKey);
  }

  @Operation(
      summary = "묶음 실행 멈추기",
      description =
          "지금 처리하는 파일은 끝까지 간다. 다음 파일로 넘어가지 않는다. runGeneration을 보내면 그 실행만 멈춘다."
              + " 보내지 않으면 지금 실행을 멈추되 다시 시작한 지 10초가 지나지 않았으면 409로 답한다.")
  @PostMapping("/{sessionId}/stop")
  public ImportSessionResponse stop(
      @PathVariable Long sessionId,
      @RequestBody(required = false) ImportSessionRequests.Stop request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.stop(principal, sessionId, request == null ? null : request.runGeneration());
  }
}
