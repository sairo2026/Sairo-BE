package com.sairo.be.domain.task.controller;

import com.sairo.be.domain.task.dto.response.OpenTaskResponses.OpenTaskList;
import com.sairo.be.domain.task.dto.response.OpenTaskResponses.OpenTaskState;
import com.sairo.be.domain.task.service.OpenTaskService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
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
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "WORK", description = "나눠 맡는 업무")
public class OpenTaskController {

  private final OpenTaskService service;

  public OpenTaskController(OpenTaskService service) {
    this.service = service;
  }

  @Operation(summary = "맡을 사람을 기다리는 업무", description = "최근에 만든 업무부터 cursor로 넘겨 본다.")
  @GetMapping("/open")
  public OpenTaskList list(
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal, cursor, size);
  }

  @Operation(
      summary = "나눠 맡을 업무 만들기",
      description = "누가 맡기 전까지 담당자는 올린 사람이다. Idempotency-Key를 지원한다.")
  @PostMapping("/open")
  @ResponseStatus(HttpStatus.CREATED)
  public OpenTaskState create(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.create(principal, idempotencyKey, body);
  }

  @Operation(summary = "있는 업무 올리기", description = "담당자 본인이나 대표가 직접 만든 미완료 업무를 올린다.")
  @PostMapping("/{taskId}/open")
  public OpenTaskState open(
      @PathVariable Long taskId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.open(principal, taskId, IfMatchVersion.parse(ifMatch));
  }

  @Operation(summary = "올린 업무 내리기", description = "아무도 맡지 않은 업무를 담당자에게 남겨 두고 내린다.")
  @DeleteMapping("/{taskId}/open")
  public OpenTaskState close(
      @PathVariable Long taskId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.close(principal, taskId, IfMatchVersion.parse(ifMatch));
  }

  @Operation(
      summary = "내가 맡기",
      description =
          "먼저 저장된 한 사람만 맡는다. 이미 누가 맡았으면 409(TASK_ALREADY_CLAIMED), 내용이 바뀌었으면"
              + " 409(VERSION_CONFLICT)다. Idempotency-Key를 지원한다.")
  @PostMapping("/{taskId}/take")
  public OpenTaskState take(
      @PathVariable Long taskId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.take(principal, taskId, IfMatchVersion.parse(ifMatch), idempotencyKey);
  }

  @Operation(summary = "맡은 업무 다시 올리기", description = "맡은 사람이나 대표가 되돌린다.")
  @PostMapping("/{taskId}/put-back")
  public OpenTaskState putBack(
      @PathVariable Long taskId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.putBack(principal, taskId, IfMatchVersion.parse(ifMatch));
  }
}
