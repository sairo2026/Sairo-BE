package com.sairo.be.domain.legal.controller;

import com.sairo.be.domain.legal.dto.response.DeletionEffectResponse;
import com.sairo.be.domain.legal.service.DeletionEffectService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/deletion-effects")
@Tag(name = "LEGAL", description = "법적 고지·권리 요청")
public class DeletionEffectController {

  private final DeletionEffectService service;

  public DeletionEffectController(DeletionEffectService service) {
    this.service = service;
  }

  @Operation(
      summary = "매물을 삭제하면 일어날 일 조회",
      description = "영구 삭제인지 보관인지, 막는 연결과 남는 연결을 돌려준다. 아무것도 바꾸지 않는다.")
  @GetMapping("/properties/{propertyId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public DeletionEffectResponse property(
      @PathVariable long propertyId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.property(principal, propertyId);
  }

  @Operation(
      summary = "고객을 삭제하면 일어날 일 조회",
      description = "영구 삭제인지 보관인지, 막는 연결과 남는 연결을 돌려준다. 아무것도 바꾸지 않는다.")
  @GetMapping("/customers/{customerId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public DeletionEffectResponse customer(
      @PathVariable long customerId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.customer(principal, customerId);
  }
}
