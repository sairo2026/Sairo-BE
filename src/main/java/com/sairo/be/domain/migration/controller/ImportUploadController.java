package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.dto.request.ImportUploadCompleteRequest;
import com.sairo.be.domain.migration.dto.request.ImportUploadCreateRequest;
import com.sairo.be.domain.migration.dto.response.ImportUploadResponse;
import com.sairo.be.domain.migration.service.ImportLargeUploadService;
import com.sairo.be.domain.migration.service.ImportPermissions;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/import-uploads")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "IMPORT", description = "데이터 이전 업로드·매핑·미리보기·실행·취소")
public class ImportUploadController {

  private final ImportPermissions permissions;
  private final ImportLargeUploadService service;

  public ImportUploadController(ImportPermissions permissions, ImportLargeUploadService service) {
    this.permissions = permissions;
    this.service = service;
  }

  @Operation(
      summary = "큰 이전 파일 올리기 시작",
      description =
          "CSV·XLSX, 기본 최대 50MB·100만 줄. 지금 한도는 이력의 largeUpload.maxBytes로 알린다. XLSX 안의 사진은"
              + " 읽지 않으며, 글자가 너무 많은 XLSX는 XLSX_TOO_LARGE로 끝나므로 CSV로 저장해 올린다. 같은 직원이 같은 내용으로 다시"
              + " 부르면 진행 중인 올리기를 돌려준다. 이미 나누기를 시작했거나 끝난 같은 파일, 시트를 고르지 않은 올리기와"
              + " 고른 올리기가 겹친 같은 파일은 409"
              + " IMPORT_UPLOAD_ALREADY_EXISTS와 existingUploadId·existingStatus로 알리며, 사용자가 확인하면"
              + " confirmDuplicate를 true로 보낸다. 다 받은 뒤 1만 줄 이하 파일로 나눠 묶음에 넣는다.")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public ImportUploadResponse create(
      @org.springframework.web.bind.annotation.RequestBody ImportUploadCreateRequest request,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.create(principal, request, idempotencyKey);
  }

  @Operation(
      summary = "조각 하나 보내기",
      description = "0부터 시작하며 순서는 상관없다. 마지막을 빼고 partBytes와 크기가 같아야 한다. 같은 조각을 다시 보내도 된다.",
      requestBody =
          @RequestBody(
              required = true,
              content =
                  @Content(
                      mediaType = "application/octet-stream",
                      schema = @Schema(type = "string", format = "binary"))))
  @PutMapping(
      path = "/{uploadId}/parts/{index}",
      consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void part(
      @PathVariable Long uploadId,
      @PathVariable Integer index,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpServletRequest request) {
    permissions.require(principal, null);
    try {
      service.part(
          principal, uploadId, index, request.getInputStream(), request.getContentLengthLong());
    } catch (IOException e) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
  }

  @Operation(summary = "받은 조각과 나누기 진행 상태")
  @GetMapping("/{uploadId}")
  public ImportUploadResponse get(
      @PathVariable Long uploadId, @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.get(principal, uploadId);
  }

  @Operation(
      summary = "다 보낸 뒤 나누기 시작",
      description =
          "여러 번 불러도 한 번만 나눈다. retryable이면 다시 불러 만든 파일 다음부터 이어간다. failureCode가 SHEET_REQUIRED면"
              + " sheetNames 가운데 하나를 sheetName으로 보낸다.")
  @PostMapping("/{uploadId}/complete")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public ImportUploadResponse complete(
      @PathVariable Long uploadId,
      @org.springframework.web.bind.annotation.RequestBody(required = false)
          ImportUploadCompleteRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    return service.complete(principal, uploadId, request == null ? null : request.sheetName());
  }

  @Operation(summary = "큰 이전 파일 올리기 취소", description = "나누는 중에는 409다. 이미 만들어진 파일은 묶음에 남는다.")
  @DeleteMapping("/{uploadId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void cancel(
      @PathVariable Long uploadId, @AuthenticationPrincipal StaffPrincipal principal) {
    permissions.require(principal, null);
    service.cancel(principal, uploadId);
  }
}
