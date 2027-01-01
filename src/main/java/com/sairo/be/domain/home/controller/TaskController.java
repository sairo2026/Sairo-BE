package com.sairo.be.domain.home.controller;

import com.sairo.be.domain.home.dto.response.TaskListItem;
import com.sairo.be.domain.home.dto.response.TaskResponse;
import com.sairo.be.domain.home.dto.response.TaskSliceResponse;
import com.sairo.be.domain.home.service.TaskService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/tasks")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "HOME", description = "업무")
public class TaskController {

  private final TaskService taskService;

  public TaskController(TaskService taskService) {
    this.taskService = taskService;
  }

  @Operation(
      summary = "업무 목록",
      description =
          "status(쉼표로 여러 값)와 assigneeMembershipId로 거른다. sourceType(쉼표로 여러 값: MANUAL, VISIT,"
              + " CONTRACT_BALANCE, CONTRACT_MATURITY), relatedCustomerId, relatedPropertyId로도 거를 수"
              + " 있다. q(선택)는 제목과 메모에 부분 일치하며 대소문자를 가리지 않고 100자를 넘으면 400이다. 앞뒤 공백만 있는 q는 무시한다."
              + " view(PERSONAL 본인이 만든 개인 업무, ASSIGNED 다른 사람이 배정한 업무, SHARED 공유 업무)로 구분하고"
              + " view=SHARED에는 participantMembershipId로 참여자를 거를 수 있다. 공유 중인 수동 업무는 대표·현재"
              + " 담당자·참여자·공유 지정자·현재 배정자·원래 담당자 범위에서만 보인다. 제한 권한 직원은 q와 상관없이 본인 담당 업무만 본다.")
  @GetMapping
  public PageResponse<TaskListItem> list(
      @RequestParam(required = false) String status,
      @RequestParam(required = false) Long assigneeMembershipId,
      @RequestParam(required = false) String sourceType,
      @RequestParam(required = false) Long relatedCustomerId,
      @RequestParam(required = false) Long relatedPropertyId,
      @RequestParam(required = false) String q,
      @RequestParam(required = false) String view,
      @RequestParam(required = false) Long participantMembershipId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return taskService.list(
        principal,
        status,
        assigneeMembershipId,
        sourceType,
        relatedCustomerId,
        relatedPropertyId,
        q,
        view,
        participantMembershipId,
        PageQuery.of(page, size));
  }

  @Schema(name = "TaskSliceCriteria")
  public record TaskSliceCriteria(
      String status,
      Long assigneeMembershipId,
      String sourceType,
      Long relatedCustomerId,
      Long relatedPropertyId,
      String q,
      String view,
      Long participantMembershipId,
      LocalDate dueFrom,
      LocalDate dueTo) {
    @Override
    public String toString() {
      return "TaskSliceCriteria[redacted]";
    }
  }

  @Schema(name = "TaskSliceRequest")
  public record TaskSliceRequest(
      @NotNull TaskSliceCriteria criteria, String sort, String cursor, Integer size) {}

  @Operation(
      summary = "전체 건수를 세지 않는 업무 목록",
      description =
          "criteria는 업무 목록과 같은 조건에 dueFrom, dueTo(양 끝 포함)를 더한다. sort는 dueDate,asc(기본),"
              + " dueDate,desc, importance,desc(중요한 것부터, 같으면 이른 예정일부터)다. nextCursor로 이어 읽는다.")
  @PostMapping("/slice")
  public ResponseEntity<TaskSliceResponse> slice(
      @Valid @RequestBody TaskSliceRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    TaskSliceCriteria criteria = request.criteria();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            taskService.slice(
                principal,
                new TaskService.SliceCriteria(
                    criteria.status(),
                    criteria.assigneeMembershipId(),
                    criteria.sourceType(),
                    criteria.relatedCustomerId(),
                    criteria.relatedPropertyId(),
                    criteria.q(),
                    criteria.view(),
                    criteria.participantMembershipId(),
                    criteria.dueFrom(),
                    criteria.dueTo()),
                request.sort(),
                request.cursor(),
                PageQuery.of(null, request.size()).size()));
  }

  @Operation(
      summary = "업무 생성",
      description =
          "수동 업무를 만든다. 제한 권한 직원은 본인만 담당자로 지정한다. GET /api/work/features의 taskCreateRetry가"
              + " true일 때만 Idempotency-Key를 지원한다.")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public TaskResponse create(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return taskService.create(principal, idempotencyKey, body);
  }

  @Operation(
      summary = "업무 한 건",
      description = "업무 목록의 한 항목과 같은 필드를 준다. 목록에서 볼 수 없는 업무와 다른 사무소의 업무, 없는 번호는 모두 404다.")
  @GetMapping("/{taskId}")
  public TaskListItem get(
      @PathVariable Long taskId, @AuthenticationPrincipal StaffPrincipal principal) {
    return taskService.get(principal, taskId);
  }

  @Operation(
      summary = "업무 수정",
      description =
          "변경할 필드만 보낸다. 자동 생성 업무는 완료 처리, 완료 취소, 메모, 중요도만 바꿀 수 있다. If-Match에 현재 version을 보낸다.")
  @PatchMapping("/{taskId}")
  public TaskResponse update(
      @PathVariable Long taskId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return taskService.update(principal, taskId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(summary = "업무 삭제", description = "수동 업무만 지운다.")
  @DeleteMapping("/{taskId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(@PathVariable Long taskId, @AuthenticationPrincipal StaffPrincipal principal) {
    taskService.delete(principal, taskId);
  }
}
