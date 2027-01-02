package com.sairo.be.domain.home.controller;

import com.sairo.be.domain.home.dto.response.ViewPreferenceResponses.ViewPreference;
import com.sairo.be.domain.home.dto.response.ViewPreferenceResponses.ViewPreferenceList;
import com.sairo.be.domain.home.service.ViewPreferenceService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IfMatchVersion;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/view-preferences")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "VIEW_PREFERENCE", description = "본인의 표·보기·메뉴 설정")
public class ViewPreferenceController {

  private final ViewPreferenceService service;

  public ViewPreferenceController(ViewPreferenceService service) {
    this.service = service;
  }

  @Operation(summary = "저장한 화면 설정 목록", description = "값은 빼고 key와 version만 돌려준다.")
  @GetMapping
  public ResponseEntity<ViewPreferenceList> list(
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(principal));
  }

  @Operation(summary = "화면 설정 조회", description = "저장한 적이 없으면 value가 null이고 version이 0이다.")
  @GetMapping("/{key}")
  public ResponseEntity<ViewPreference> get(
      @PathVariable String key, @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.get(principal, key));
  }

  @Operation(
      summary = "화면 설정 저장",
      description = "처음 저장할 때는 If-Match를 보내지 않고, 고칠 때는 현재 version을 보낸다. value는 16KB 이하의 JSON 객체다.")
  @PutMapping("/{key}")
  public ViewPreference save(
      @PathVariable String key,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.save(
        principal, key, ifMatch == null ? null : IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(summary = "화면 설정 초기화", description = "If-Match에 현재 version을 보낸다.")
  @DeleteMapping("/{key}")
  public ViewPreference reset(
      @PathVariable String key,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.reset(principal, key, IfMatchVersion.parse(ifMatch));
  }
}
