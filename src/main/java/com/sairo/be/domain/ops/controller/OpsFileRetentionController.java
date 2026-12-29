package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.dto.request.OpsFileRetentionRequests.HoldRequest;
import com.sairo.be.domain.ops.dto.request.OpsFileRetentionRequests.ReleaseRequest;
import com.sairo.be.domain.ops.dto.response.OpsFileRetentionResponses.Item;
import com.sairo.be.domain.ops.dto.response.OpsFileRetentionResponses.Summary;
import com.sairo.be.domain.ops.service.OpsFileRetentionService;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/file-retention")
@RequiresAccess(AccessPermission.OPERATOR)
@RequiresOperatorRole(OperatorRole.PRIVACY)
@Tag(name = "OPS", description = "업로드 파일 보관·삭제")
public class OpsFileRetentionController {

  private final OpsFileRetentionService service;

  public OpsFileRetentionController(OpsFileRetentionService service) {
    this.service = service;
  }

  @Operation(summary = "파일 보관 현황", description = "자동 삭제 스위치 상태와 대기·기한 초과·보류·삭제 건수를 돌려준다.")
  @GetMapping("/summary")
  public Summary summary() {
    return service.summary();
  }

  @Operation(
      summary = "파일 보관 대상 목록",
      description =
          "targetType(REGISTRATION_EVIDENCE, IMPORT_SOURCE_FILE)·state(PENDING, OVERDUE, HELD, FAILED, DELETED)로 거른다.")
  @GetMapping
  public PageResponse<Item> list(
      @RequestParam(required = false) String targetType,
      @RequestParam(required = false) String state,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size) {
    return service.list(targetType, state, PageQuery.of(page, size));
  }

  @Operation(
      summary = "삭제 보류",
      description =
          "5분 재인증이 필요하다. 1~90일 동안 자동 삭제에서 빼고 사유는 보류 기록에만 둔다. 감사 기록에는 보류 기록 번호와 사유 글자 수만 남긴다. 잠금을 얻다가 DB 연결이 끊기면 503이고 바뀐 것은 없다.")
  @PostMapping("/{id}/hold")
  public Item hold(
      @PathVariable Long id,
      @Valid @RequestBody HoldRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.hold(principal.operatorId(), id, request, session);
  }

  @Operation(
      summary = "보류 해제",
      description =
          "5분 재인증이 필요하다. 보류를 풀면 기한이 지난 대상은 다음 정리 때 삭제된다. 해제 사유는 문장을 저장하지 않고 감사 기록에 유무와 글자 수만 남긴다. 삭제가 진행 중이면 409다. 잠금을 얻다가 DB 연결이 끊기면 503이고 바뀐 것은 없다.")
  @PostMapping("/{id}/release")
  public Item release(
      @PathVariable Long id,
      @Valid @RequestBody(required = false) ReleaseRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.release(principal.operatorId(), id, request, session);
  }
}
