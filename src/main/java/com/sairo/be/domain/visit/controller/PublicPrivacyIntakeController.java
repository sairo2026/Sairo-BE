package com.sairo.be.domain.visit.controller;

import com.sairo.be.domain.visit.dto.response.GuestPrivacyIntakeResponse;
import com.sairo.be.domain.visit.dto.response.GuestPrivacyIntakeStatusResponse;
import com.sairo.be.domain.visit.service.GuestPrivacyIntakeService;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.web.ClientRequestInfo;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/public/privacy-intakes")
@Tag(name = "RESPOND", description = "비회원 링크 응답")
public class PublicPrivacyIntakeController {

  private final GuestPrivacyIntakeService intakeService;

  public PublicPrivacyIntakeController(GuestPrivacyIntakeService intakeService) {
    this.intakeService = intakeService;
  }

  @Operation(
      summary = "비회원 개인정보 권리 요청 접수",
      description =
          "링크 토큰을 본문으로 받는다. 개인정보 안내 버전이 시행 버전과 다르면 409다. 기능이 켜져 있으면 30일간 유효한 확인 코드(receiptCode)와 만료 시각을 돌려준다.")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public GuestPrivacyIntakeResponse receive(
      @RequestBody JsonNode body, HttpServletRequest request, HttpServletResponse response) {
    response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
    ClientRequestInfo client = ClientRequestInfo.from(request);
    return intakeService.receive(body, client.ipAddress(), client.userAgent());
  }

  @Operation(
      summary = "비회원 권리 요청 처리 상태 조회",
      description =
          "접수 때 한 번 받은 확인 코드를 본문으로 보낸다. 로그인이 필요 없고 코드에 해당하는 접수 한 건의 상태만 돌려준다. 모르는 코드나 만료된 코드는 404, 기능이 꺼져"
              + " 있으면 403이다.")
  @PostMapping("/status")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public GuestPrivacyIntakeStatusResponse status(
      @RequestBody JsonNode body, HttpServletRequest request, HttpServletResponse response) {
    response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
    return intakeService.status(body, ClientRequestInfo.from(request).ipAddress());
  }
}
