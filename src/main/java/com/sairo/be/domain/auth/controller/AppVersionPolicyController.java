package com.sairo.be.domain.auth.controller;

import com.sairo.be.domain.auth.dto.response.AppVersionPolicyResponse;
import com.sairo.be.domain.auth.service.AppVersionPolicyService;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.web.ClientRequestInfo;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@Tag(name = "MOBILE", description = "모바일 앱 기기 등록·버전 정책·앱 로그인")
public class AppVersionPolicyController {

  private final AppVersionPolicyService policyService;

  public AppVersionPolicyController(AppVersionPolicyService policyService) {
    this.policyService = policyService;
  }

  @Operation(
      summary = "모바일 앱 버전 정책 조회",
      description = "플랫폼과 빌드 번호로 지원 상태(SUPPORTED, UPDATE_RECOMMENDED, UPDATE_REQUIRED)를 돌려준다.")
  @SecurityRequirements
  @RequiresAccess(AccessPermission.PUBLIC)
  @GetMapping("/api/public/app-version-policy")
  public ResponseEntity<AppVersionPolicyResponse> policy(
      @RequestParam(required = false) String platform,
      @RequestParam(required = false) String build,
      HttpServletRequest request) {
    AppVersionPolicyResponse body =
        policyService.lookup(platform, build, ClientRequestInfo.from(request).ipAddress());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
