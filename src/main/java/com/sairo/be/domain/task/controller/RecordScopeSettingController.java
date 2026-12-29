package com.sairo.be.domain.task.controller;

import com.sairo.be.domain.task.dto.response.RecordScopeResponses.Preview;
import com.sairo.be.domain.task.dto.response.RecordScopeResponses.Setting;
import com.sairo.be.domain.task.service.RecordScopeSettingService;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/offices/current/record-scope")
@RequiresAccess(AccessPermission.OWNER)
@Tag(name = "WORK", description = "직원이 볼 수 있는 기록의 범위")
public class RecordScopeSettingController {

  private final RecordScopeSettingService service;

  public RecordScopeSettingController(RecordScopeSettingService service) {
    this.service = service;
  }

  @Operation(
      summary = "직원 기록 범위 조회",
      description = "저장한 적이 없으면 ALL과 version 1이다. 좁혀도 맡은 계약의 당사자 이름은 보입니다.")
  @GetMapping
  public ResponseEntity<Setting> get(@AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(principal));
  }

  @Operation(
      summary = "직원 기록 범위 저장",
      description = "If-Match에 조회한 version을 보낸다. members는 전체를 대체한다. 다음 요청부터 바로 적용된다.")
  @PutMapping
  public Setting save(
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.save(principal, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(
      summary = "저장 전 미리보기",
      description = "저장하지 않고 직원별로 새로 보이지 않게 되는 건수를 준다. 500건을 넘으면 orMore가 true다.")
  @PostMapping("/preview")
  public ResponseEntity<Preview> preview(
      @RequestBody JsonNode body, @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.preview(principal, body));
  }
}
