package com.sairo.be.domain.auth.controller;

import com.sairo.be.domain.auth.dto.request.DeviceRegisterRequest;
import com.sairo.be.domain.auth.dto.request.DeviceUnregisterRequest;
import com.sairo.be.domain.auth.dto.response.DeviceListResponse;
import com.sairo.be.domain.auth.dto.response.DeviceResponse;
import com.sairo.be.domain.auth.service.MobileDeviceService;
import com.sairo.be.domain.auth.service.MobileDeviceService.Registration;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/devices")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "MOBILE", description = "모바일 앱 기기 등록·버전 정책·앱 로그인")
public class MobileDeviceController {

  private final MobileDeviceService deviceService;

  public MobileDeviceController(MobileDeviceService deviceService) {
    this.deviceService = deviceService;
  }

  @Operation(
      summary = "모바일 기기 등록",
      description =
          "푸시 토큰을 본인 계정에 등록한다. 같은 토큰을 다시 보내면 정보를 갱신하고 같은 ID를 돌려준다(새로 만들면 201, 갱신이면 200). "
              + "다른 계정에 등록돼 있던 같은 토큰은 이 계정으로 옮겨진다. 계정당 기기 수 상한을 넘으면 422 DEVICE_LIMIT_EXCEEDED다."
              + " 기기 등록이 개방되지 않았으면 403 FEATURE_NOT_OPEN이다.")
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "새 기기를 등록했다."),
    @ApiResponse(responseCode = "200", description = "이미 등록된 토큰의 정보를 갱신했다."),
    @ApiResponse(responseCode = "403", description = "기기 등록을 사용할 수 없다.")
  })
  @PostMapping
  public ResponseEntity<DeviceResponse> register(
      @Valid @RequestBody DeviceRegisterRequest request,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpServletRequest httpRequest) {
    HttpSession session = httpRequest.getSession(false);
    Registration registration =
        deviceService.register(principal, session == null ? null : session.getId(), request);
    return ResponseEntity.status(registration.created() ? HttpStatus.CREATED : HttpStatus.OK)
        .body(registration.device());
  }

  @Operation(summary = "내 모바일 기기 목록", description = "본인이 등록한 기기만 돌려준다. 토큰은 담지 않는다.")
  @GetMapping
  public DeviceListResponse list(@AuthenticationPrincipal StaffPrincipal principal) {
    return deviceService.list(principal);
  }

  @Operation(
      summary = "모바일 기기 해제",
      description = "본인 기기만 지울 수 있다. 없거나 다른 사람의 기기면 404다. 이미 지워졌다면 404이므로 재시도 때는 성공으로 본다.")
  @DeleteMapping("/{deviceId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void unregister(
      @PathVariable Long deviceId, @AuthenticationPrincipal StaffPrincipal principal) {
    deviceService.unregister(principal, deviceId);
  }

  @Operation(
      summary = "푸시 토큰으로 기기 해제",
      description = "토큰이 본인 기기와 맞으면 지운다. 없거나 다른 사람의 토큰이어도 같은 204로 답해 재시도해도 결과가 같다.")
  @PostMapping("/unregister")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void unregisterByToken(
      @Valid @RequestBody DeviceUnregisterRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    deviceService.unregisterByToken(principal, request);
  }
}
