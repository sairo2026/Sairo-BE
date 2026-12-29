package com.sairo.be.domain.office.controller;

import com.sairo.be.domain.office.dto.request.OfficeLookupRequest;
import com.sairo.be.domain.office.dto.request.OfficeRegistrationCancelRequest;
import com.sairo.be.domain.office.dto.request.OfficeRegistrationCreateRequest;
import com.sairo.be.domain.office.dto.response.OfficeLookupResponse;
import com.sairo.be.domain.office.dto.response.OfficeRegistrationCancelResponse;
import com.sairo.be.domain.office.dto.response.OfficeRegistrationCreateResponse;
import com.sairo.be.domain.office.dto.response.OfficeRegistrationEvidenceResponse;
import com.sairo.be.domain.office.dto.response.OfficeRegistrationStatusResponse;
import com.sairo.be.domain.office.dto.response.ReapplicationStartResponse;
import com.sairo.be.domain.office.service.EvidenceSubmissionService;
import com.sairo.be.domain.office.service.OfficeRegistrationService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PartUploads;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.io.IOException;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@Profile("!migrate")
@RestController
@RequestMapping("/api")
@RequiresAccess(AccessPermission.AUTHENTICATED)
@Tag(name = "OFFICE", description = "사무소 등록 신청과 증빙 제출")
public class OfficeRegistrationController {

  private final OfficeRegistrationService registrationService;
  private final EvidenceSubmissionService evidenceSubmissionService;

  public OfficeRegistrationController(
      OfficeRegistrationService registrationService,
      EvidenceSubmissionService evidenceSubmissionService) {
    this.registrationService = registrationService;
    this.evidenceSubmissionService = evidenceSubmissionService;
  }

  @Operation(
      summary = "사무소 존재 여부 조회",
      description = "개설등록관청과 개설등록번호로 기존 사무소가 있는지 확인한다. 호출 한도는 사용자당 10분에 10회이며 넘으면 429다.")
  @GetMapping("/offices/lookup")
  public OfficeLookupResponse lookup(
      @Valid @ModelAttribute OfficeLookupRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return registrationService.lookup(principal.userId(), request);
  }

  @Operation(summary = "사무소 등록 신청 작성", description = "작성 중 상태의 신청을 만든다. 증빙 제출이 성공해야 심사가 시작된다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/office-registrations")
  @ResponseStatus(HttpStatus.CREATED)
  public OfficeRegistrationCreateResponse create(
      @Valid @RequestBody OfficeRegistrationCreateRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return registrationService.create(principal.userId(), request);
  }

  @Operation(
      summary = "증빙서류 제출",
      description =
          "evidenceType과 file을 같은 순서로 반복해 보낸다. 성공하면 심사 중으로 전이한다. 작성 중이거나 보완 요청을 받은 신청이 현행 문구의 사무소"
              + " 등록 고지 확인(OFFICE_REGISTER)과 연결되어 있지 않으면, 법적 고지 강제 설정이 켜진 동안"
              + " legalNoticeItemCode·legalNoticeVersion·legalNoticeContentHash 세 값을 함께 보내야 한다(없으면"
              + " 400, 현행 문구와 다르면 409 LEGAL_NOTICE_STALE). 값이 맞으면 상태 전이와 같은 트랜잭션에서 이 신청에 연결해 기록한다."
              + " 이미 연결된 현행 확인이 있으면 이 값은 무시한다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/office-registrations/{registrationId}/evidence")
  public OfficeRegistrationEvidenceResponse submitEvidence(
      @PathVariable Long registrationId,
      @RequestParam("evidenceType") List<String> evidenceTypes,
      @RequestParam(value = "file", required = false) List<MultipartFile> files,
      @Parameter(description = "나눠 올린 파일 번호. file 대신 evidenceType과 같은 순서로 보낸다.")
          @RequestParam(value = "uploadId", required = false)
          List<Long> uploadIds,
      @Parameter(description = "법적 고지 확인 항목 코드(카탈로그의 OFFICE_REGISTER 값)")
          @RequestParam(value = "legalNoticeItemCode", required = false)
          String legalNoticeItemCode,
      @Parameter(description = "확인한 문구 버전")
          @RequestParam(value = "legalNoticeVersion", required = false)
          String legalNoticeVersion,
      @Parameter(description = "확인한 문구의 내용 해시")
          @RequestParam(value = "legalNoticeContentHash", required = false)
          String legalNoticeContentHash,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return evidenceSubmissionService.submit(
        principal.userId(),
        registrationId,
        evidenceTypes,
        files,
        uploadIds,
        legalNoticeItemCode,
        legalNoticeVersion,
        legalNoticeContentHash);
  }

  @Operation(
      summary = "등록 증빙 나눠 올리기 시작",
      description = "같은 사람이 같은 내용으로 다시 부르면 진행 중인 올리기를 돌려준다. 조각을 다 보낸 뒤 제출 요청에 uploadId를 보낸다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/office-registrations/{registrationId}/evidence-uploads")
  @ResponseStatus(HttpStatus.CREATED)
  public PartUploads.Progress startEvidenceUpload(
      @PathVariable Long registrationId,
      @RequestBody PartUploads.Start request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return evidenceSubmissionService.startUpload(principal.userId(), registrationId, request);
  }

  @Operation(summary = "등록 증빙 조각 하나 보내기", description = "0부터 시작하며 같은 조각을 다시 보내도 된다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PutMapping(
      path = "/office-registrations/{registrationId}/evidence-uploads/{uploadId}/parts/{index}",
      consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void putEvidencePart(
      @PathVariable Long registrationId,
      @PathVariable Long uploadId,
      @PathVariable Integer index,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpServletRequest request) {
    try {
      evidenceSubmissionService.uploadPart(
          principal.userId(),
          registrationId,
          uploadId,
          index,
          request.getInputStream(),
          request.getContentLengthLong());
    } catch (IOException e) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
  }

  @Operation(summary = "등록 증빙 나눠 올리기 상태")
  @GetMapping("/office-registrations/{registrationId}/evidence-uploads/{uploadId}")
  public PartUploads.Progress getEvidenceUpload(
      @PathVariable Long registrationId,
      @PathVariable Long uploadId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return evidenceSubmissionService.uploadProgress(principal.userId(), registrationId, uploadId);
  }

  @Operation(summary = "등록 증빙 나눠 올리기 취소")
  @DeleteMapping("/office-registrations/{registrationId}/evidence-uploads/{uploadId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void cancelEvidenceUpload(
      @PathVariable Long registrationId,
      @PathVariable Long uploadId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    evidenceSubmissionService.cancelUpload(principal.userId(), registrationId, uploadId);
  }

  @Operation(summary = "본인 최신 신청 상태 조회")
  @GetMapping("/office-registrations/me")
  public OfficeRegistrationStatusResponse latest(
      @AuthenticationPrincipal StaffPrincipal principal) {
    return registrationService.latest(principal.userId());
  }

  @Operation(summary = "신청 취소", description = "작성 중, 심사 중, 보완 요청 상태의 신청만 취소한다.")
  @PostMapping("/office-registrations/{registrationId}/cancel")
  public OfficeRegistrationCancelResponse cancel(
      @PathVariable Long registrationId,
      @Valid @RequestBody(required = false) OfficeRegistrationCancelRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return registrationService.cancel(principal.userId(), registrationId, request);
  }

  @Operation(summary = "반려 재신청 시작", description = "반려된 신청을 해결됨으로 표시한다. 새 신청은 이어서 직접 작성한다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/office-registrations/{registrationId}/reapplication-start")
  public ReapplicationStartResponse startReapplication(
      @PathVariable Long registrationId, @AuthenticationPrincipal StaffPrincipal principal) {
    return registrationService.startReapplication(principal.userId(), registrationId);
  }
}
