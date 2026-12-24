package com.sairo.be.domain.legal.controller;

import com.sairo.be.domain.legal.dto.request.LegalNoticeConfirmRequest;
import com.sairo.be.domain.legal.dto.response.LegalNoticeCatalogResponse;
import com.sairo.be.domain.legal.dto.response.LegalNoticeConfirmationResponse;
import com.sairo.be.domain.legal.dto.response.LegalNoticeStatusResponse;
import com.sairo.be.domain.legal.service.LegalNoticeService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.web.ClientRequestInfo;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.Duration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/legal-notices")
@Tag(name = "LEGAL", description = "약관·법률 고지")
public class LegalNoticeController {

  private static final CacheControl CACHE =
      CacheControl.maxAge(Duration.ofSeconds(300)).cachePublic();

  private final LegalNoticeService legalNoticeService;

  public LegalNoticeController(LegalNoticeService legalNoticeService) {
    this.legalNoticeService = legalNoticeService;
  }

  @Operation(
      summary = "법적 고지 문구 카탈로그 조회",
      description =
          "로그인 없이 호출한다. 경로(SIGNUP, OFFICE_REGISTER, STAFF_REQUEST, INVITE_ACCEPT,"
              + " STAFF_APPROVE, EXISTING_USER_NOTICE)마다 현행 항목 코드, 문구 버전, 제목, 본문, 확인 항목 문구,"
              + " 내용 해시를 돌려준다. 확인을 기록할 때는 이 값을 그대로 돌려보내야 하며 문구가 바뀌면 버전과 해시가 함께 바뀐다."
              + " 호출 한도는 IP당 분당 60회이며 넘으면 429다.")
  @GetMapping("/catalog")
  @RequiresAccess(AccessPermission.PUBLIC)
  public ResponseEntity<LegalNoticeCatalogResponse> catalog(HttpServletRequest request) {
    LegalNoticeCatalogResponse body =
        legalNoticeService.catalog(ClientRequestInfo.from(request).ipAddress());
    return ResponseEntity.ok().cacheControl(CACHE).body(body);
  }

  @Operation(
      summary = "법적 고지 확인 기록",
      description =
          "이 API로는 기존 이용자 변경 고지(EXISTING_USER_NOTICE)만 기록한다. 카탈로그의 항목 코드·버전·내용 해시와 정확히"
              + " 같을 때만 기록하고 다르면 409(LEGAL_NOTICE_STALE)다. 같은 계정·버전은 한 번만 쌓이며 다시 보내면 기존 기록을"
              + " 돌려준다(alreadyConfirmed=true). 변경 고지 대상이 아닌 계정(휴대폰이 없거나, 가입 고지를 이미 확인했거나, 비활성 계정)은 새로 기록하지 않고 400(routeCode NOT_APPLICABLE)이다. 문구 버전이 바뀐 뒤의 확인은 RECONFIRM으로 쌓는다. 가입(SIGNUP)·사무소"
              + " 등록(OFFICE_REGISTER)·참여 요청(STAFF_REQUEST)·초대 수락(INVITE_ACCEPT)·직원 승인(STAFF_APPROVE)은 각 요청 본문의"
              + " legalNoticeConfirmation으로만 기록하며 이 API로 보내면 400(routeCode NOT_ALLOWED)이다. 호출 한도는 사용자당 분당 30회다.")
  @PostMapping("/confirmations")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  public LegalNoticeConfirmationResponse confirm(
      @Valid @RequestBody LegalNoticeConfirmRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return legalNoticeService.confirm(principal.userId(), request);
  }

  @Operation(
      summary = "내 법적 고지 확인 상태 조회",
      description =
          "경로별로 현행 문구 버전을 확인했는지와 이전 버전만 확인해 다시 확인이 필요한지를 돌려준다. officeId를 주면 그 사무소와 묶인"
              + " 확인만 센다(본인 소속 사무소여야 하며 아니면 404). legalNoticePending은 휴대폰이 있는 활성 계정이"
              + " 기존 이용자 변경 고지(EXISTING_USER_NOTICE)의 현행 버전을 아직 확인하지 않았고 가입 확인(SIGNUP) 기록(버전 무관)도 없을 때 true다.")
  @GetMapping("/status")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  public LegalNoticeStatusResponse status(
      @RequestParam(required = false) Long officeId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return legalNoticeService.status(principal.userId(), officeId);
  }
}
