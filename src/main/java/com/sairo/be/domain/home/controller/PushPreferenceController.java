package com.sairo.be.domain.home.controller;

import com.sairo.be.domain.home.dto.request.PushPreferencesUpdateRequest;
import com.sairo.be.domain.home.dto.response.PushPreferencesResponse;
import com.sairo.be.domain.home.service.PushPreferenceService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/me/push-preferences")
@RequiresAccess(AccessPermission.AUTHENTICATED)
@Tag(name = "MOBILE", description = "모바일 앱 기기 등록·버전 정책·앱 로그인")
public class PushPreferenceController {

  private final PushPreferenceService service;

  public PushPreferenceController(PushPreferenceService service) {
    this.service = service;
  }

  @Operation(
      summary = "휴대폰 푸시 수신 설정 조회",
      description =
          "끌 수 있는 묶음의 켜짐 여부와 끌 수 없는 묶음을 돌려준다. 저장한 적이 없으면 모두 켜져 있다. 푸시를 열지 않았거나 이 사무소가 대상이 아니면 404다.")
  @GetMapping
  public PushPreferencesResponse get(@AuthenticationPrincipal StaffPrincipal principal) {
    return service.get(principal.userId(), principal.officeId());
  }

  @Operation(
      summary = "휴대폰 푸시 수신 설정 변경",
      description =
          "보낸 묶음만 바꾼다. 끌 수 없는 묶음이나 모르는 묶음이면 400이다. 알림함과 이메일에는 영향이 없다. 푸시를 열지 않았거나 이 사무소가 대상이 아니면 404다.")
  @PutMapping
  public PushPreferencesResponse update(
      @Valid @RequestBody PushPreferencesUpdateRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.update(principal.userId(), principal.officeId(), request.categories());
  }
}
