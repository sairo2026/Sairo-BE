package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.dto.response.ExportScheduleResponse;
import com.sairo.be.domain.migration.service.ExportScheduleService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/exports/schedule")
@RequiresAccess(AccessPermission.OWNER)
@Tag(name = "EXPORT", description = "데이터 내보내기와 허용 표 정책")
public class ExportScheduleController {

  private final ExportScheduleService service;

  public ExportScheduleController(ExportScheduleService service) {
    this.service = service;
  }

  @Operation(summary = "정기 내보내기 예약과 최근 실행 결과", description = "대표만 조회한다. 저장한 적이 없으면 version은 0이다.")
  @GetMapping
  public ExportScheduleResponse get(@AuthenticationPrincipal StaffPrincipal principal) {
    return service.get(principal);
  }

  @Operation(
      summary = "정기 내보내기 예약 저장",
      description =
          "처음 저장할 때는 If-Match를 보내지 않고, 다음부터는 현재 version을 보낸다. 켜는 저장은 최근 10분 이내 재인증이 필요하다.")
  @PutMapping
  public ExportScheduleResponse save(
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      HttpSession session,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.save(principal, session, ifMatch, body);
  }
}
