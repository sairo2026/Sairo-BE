package com.sairo.be.domain.task.controller;

import com.sairo.be.domain.task.dto.response.WorkResponses.ChangeResult;
import com.sairo.be.domain.task.dto.response.WorkResponses.CustomerBrief;
import com.sairo.be.domain.task.dto.response.WorkResponses.EditItem;
import com.sairo.be.domain.task.dto.response.WorkResponses.LookupResult;
import com.sairo.be.domain.task.dto.response.WorkResponses.SharedTaskResult;
import com.sairo.be.domain.task.dto.response.WorkResponses.SharesResult;
import com.sairo.be.domain.task.service.WorkAssignmentService;
import com.sairo.be.domain.task.service.WorkQueryService;
import com.sairo.be.domain.task.service.WorkShareService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api")
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "WORK", description = "공유 업무, 배정, 회수, 공동 담당")
public class WorkController {

  private final WorkAssignmentService assignmentService;
  private final WorkShareService shareService;
  private final WorkQueryService queryService;

  public WorkController(
      WorkAssignmentService assignmentService,
      WorkShareService shareService,
      WorkQueryService queryService) {
    this.assignmentService = assignmentService;
    this.shareService = shareService;
    this.queryService = queryService;
  }

  @Operation(
      summary = "고객·매물·업무 일괄 재배정",
      description =
          "items(targetType CUSTOMER·PROPERTY·TASK, targetId, version) 최대 100건을 toMembershipId에게 한"
              + " 번에 배정한다. 한 건이라도 실패하면 아무것도 바뀌지 않는다. version이 다르면 409(VERSION_CONFLICT)다."
              + " 409에는 막힌 항목의 종류·번호·코드(conflicts)와 볼 수 없어 뺀 항목 수(hiddenConflictCount)가 붙는다. 고객·매물은 승인된"
              + " 대표·중개사에게만 배정할 수 있다. 자동 생성 업무는 403(AUTO_TASK_IMMUTABLE)이다. Idempotency-Key를 보내면 같은"
              + " 키의 재요청은 첫 응답을 돌려준다.")
  @PostMapping("/work/reassign")
  public ChangeResult reassign(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return assignmentService.reassign(principal, idempotencyKey, body);
  }

  @Operation(
      summary = "배정 회수",
      description =
          "배정한 사람 또는 대표가 배정을 되돌린다. 직전 담당자가 지금도 맡을 수 있으면 그에게, 아니면 회수한 사람에게 돌아간다."
              + " 공유 업무를 맡은 사람은 스스로 놓을 수 있다. 배정 이력이 없거나 그 뒤 담당자가 바뀐 대상은 409(INVALID_TRANSITION)이다.")
  @PostMapping("/work/recall")
  public ChangeResult recall(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return assignmentService.recall(principal, idempotencyKey, body);
  }

  @Operation(
      summary = "공동 담당 대상 설정",
      description =
          "고객·매물·수동 업무의 공동 담당 대상을 membershipIds(최대 20명)로 통째로 바꾼다(빈 배열이면 해제). 승인된 대표·중개사만 지정할 수 있다."
              + " expectedMembershipIds에 GET /api/work/lookup의 해당 항목 sharedMembers[].membershipId를"
              + " 모두 보낸다(없으면 빈 배열). 두 배열은 필수다. 조회 후 공동 담당자가 바뀌었으면 순서와 무관하게 409(VERSION_CONFLICT)이며"
              + " 다시 조회하고 변경 사항을 확인한 뒤 저장한다. 수동 업무는 대표·담당자·현재 배정자·기존 참여자만 공유를 바꿀 수 있다."
              + " 선점자를 제외하려면 먼저 반납하거나 재배정한다. 중개보조원의 접근 범위는 넓히지 않는다.")
  @PutMapping("/work/shares/{targetType}/{targetId}")
  public SharesResult replaceShares(
      @PathVariable String targetType,
      @PathVariable Long targetId,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return shareService.replaceShares(principal, targetType, targetId, body);
  }

  @Operation(
      summary = "배정자·원본 소유자·공동 담당 조회",
      description =
          "targetType과 쉼표로 구분한 ids(최대 100개)의 담당자, 배정자, 일괄 인계 전 원래 소유자, 공동 담당 대상을 돌려준다."
              + " 없거나 볼 수 없는 대상은 결과에서 빠진다.")
  @GetMapping("/work/lookup")
  public LookupResult lookup(
      @RequestParam String targetType,
      @RequestParam String ids,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.lookup(principal, targetType, ids);
  }

  @Operation(
      summary = "고객·매물 기본 정보 수정 이력",
      description = "대표 전용이다. 직접 수정한 항목 이름과 소속 번호·시각·버전을 최신순으로 돌려준다. 입력값은 보관하지 않는다.")
  @GetMapping("/work/edits/{targetType}/{targetId}")
  @RequiresAccess(AccessPermission.OWNER)
  public PageResponse<EditItem> edits(
      @PathVariable String targetType,
      @PathVariable Long targetId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.edits(principal, targetType, targetId, PageQuery.of(page, size));
  }

  @Operation(
      summary = "담당자별 고객 목록",
      description =
          "managingMembershipId로 담당자를, sharedWithMembershipId로 공동 담당자를, q로 이름 부분 일치(대소문자 무시, 최대"
              + " 100자)를 거른다. 병합·보관된 고객은 제외한다. 이름 순이며 개인정보는 이름만 돌려준다.")
  @GetMapping("/work/customers")
  public PageResponse<CustomerBrief> customers(
      @RequestParam(required = false) Long managingMembershipId,
      @RequestParam(required = false) Long sharedWithMembershipId,
      @RequestParam(required = false) String q,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.customers(
        principal, managingMembershipId, sharedWithMembershipId, q, PageQuery.of(page, size));
  }

  @Operation(
      summary = "공유 업무 생성",
      description =
          "만든 사람이 우선 담당자이고 participantMembershipIds(승인된 대표·중개사)와 함께 공유 업무가 된다. 참여자는"
              + " POST /api/tasks/{taskId}/claim으로 맡는다. Idempotency-Key를 지원한다.")
  @PostMapping("/tasks/shared")
  @ResponseStatus(HttpStatus.CREATED)
  public SharedTaskResult createSharedTask(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return shareService.createSharedTask(principal, idempotencyKey, body);
  }

  @Operation(
      summary = "공유 업무 맡기",
      description =
          "공유 업무의 참여자가 담당자가 된다. If-Match에 업무 version을 보낸다. 이미 선점·배정·인계한 업무는 409다."
              + " 반납한 공유 업무는 최신 버전으로 다시 맡을 수 있다."
              + " Idempotency-Key를 지원한다.")
  @PostMapping("/tasks/{taskId}/claim")
  public ChangeResult claim(
      @PathVariable Long taskId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return assignmentService.claim(
        principal, taskId, IfMatchVersion.parse(ifMatch), idempotencyKey);
  }
}
