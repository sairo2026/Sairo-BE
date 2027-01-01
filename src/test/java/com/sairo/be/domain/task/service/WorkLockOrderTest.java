package com.sairo.be.domain.task.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.MembershipRecordRepository.Row;
import com.sairo.be.domain.office.service.MemberWorkHandoverService;
import com.sairo.be.domain.office.service.WorkHandoverCommandService;
import com.sairo.be.domain.task.dto.response.WorkResponses.ConflictItem;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.domain.task.repository.WorkRepository.Member;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class WorkLockOrderTest {

  private static final long OFFICE = 5L;
  private static final long CALLER = 11L;
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), java.time.ZoneOffset.UTC);
  private static final JsonMapper MAPPER = new JsonMapper();

  private final OfficeMembershipLock officeLock = mock(OfficeMembershipLock.class);
  private final IdempotentRequests idempotent = mock(IdempotentRequests.class);
  private final NotificationPublisher publisher = mock(NotificationPublisher.class);
  private final WorkRepository work = mock(WorkRepository.class);
  private final StaffPrincipal owner =
      new StaffPrincipal(1L, CALLER, OFFICE, "대표", StaffRole.OWNER);

  private JsonNode json(String text) {
    return MAPPER.readTree(text);
  }

  @Test
  void 지정_인계는_사무소_락을_잡고_호출자_재확인을_한_뒤에야_멱등_실행으로_들어간다() {
    MembershipRecordRepository repository = mock(MembershipRecordRepository.class);
    Row row = mock(Row.class);
    when(row.officeId()).thenReturn(OFFICE);
    when(row.userId()).thenReturn(owner.userId());
    when(row.status()).thenReturn(OfficeMembershipStatus.APPROVED);
    when(row.role()).thenReturn(OfficeMembershipRole.OWNER);
    when(repository.find(CALLER)).thenReturn(Optional.of(row));
    WorkHandoverCommandService service =
        new WorkHandoverCommandService(
            repository,
            mock(MemberWorkHandoverService.class),
            officeLock,
            idempotent,
            publisher,
            CLOCK);

    catchThrowable(() -> service.handOver(owner, 21L, json("{\"toMembershipId\":22}"), "k"));

    InOrder order = inOrder(officeLock, repository, idempotent);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(repository).find(CALLER);
    order
        .verify(idempotent)
        .execute(
            any(),
            any(),
            any(),
            any(),
            any(),
            org.mockito.ArgumentMatchers.anyInt(),
            any(Supplier.class));
  }

  @Test
  void 지정_인계는_락_뒤에_호출자가_더는_대표가_아니면_멱등_실행에_들어가지_않는다() {
    MembershipRecordRepository repository = mock(MembershipRecordRepository.class);
    Row row = mock(Row.class);
    when(row.officeId()).thenReturn(OFFICE);
    when(row.userId()).thenReturn(owner.userId());
    when(row.status()).thenReturn(OfficeMembershipStatus.APPROVED);
    when(row.role()).thenReturn(OfficeMembershipRole.AGENT);
    when(repository.find(CALLER)).thenReturn(Optional.of(row));
    WorkHandoverCommandService service =
        new WorkHandoverCommandService(
            repository,
            mock(MemberWorkHandoverService.class),
            officeLock,
            idempotent,
            publisher,
            CLOCK);

    Throwable thrown =
        catchThrowable(() -> service.handOver(owner, 21L, json("{\"toMembershipId\":22}"), "k"));

    assertThat(thrown).isInstanceOf(BusinessException.class);
    assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN);
    verify(idempotent, never())
        .execute(
            any(),
            any(),
            any(),
            any(),
            any(),
            org.mockito.ArgumentMatchers.anyInt(),
            any(Supplier.class));
  }

  @Test
  void 재배정_회수_맡기는_공유_락을_잡고_호출자_재확인을_한_뒤에_멱등_실행으로_들어간다() {
    when(work.member(anyLong(), eq(CALLER)))
        .thenReturn(Optional.of(new Member(CALLER, 1L, "OWNER", "APPROVED")));
    WorkAssignmentService service =
        new WorkAssignmentService(
            work,
            mock(WorkAssignmentEvents.class),
            officeLock,
            idempotent,
            publisher,
            mock(RecordScope.class),
            CLOCK);
    String item = "{\"targetType\":\"TASK\",\"targetId\":3,\"version\":0}";

    catchThrowable(
        () ->
            service.reassign(
                owner, "k1", json("{\"toMembershipId\":22,\"items\":[" + item + "]}")));
    catchThrowable(() -> service.recall(owner, "k2", json("{\"items\":[" + item + "]}")));
    catchThrowable(() -> service.claim(owner, 3L, 0L, "k3"));

    InOrder order = inOrder(officeLock, work, idempotent);
    for (int i = 0; i < 3; i++) {
      order.verify(officeLock).lockShared(OFFICE);
      order.verify(work).member(OFFICE, CALLER);
      order
          .verify(idempotent)
          .execute(
              any(),
              any(),
              any(),
              any(),
              any(),
              org.mockito.ArgumentMatchers.anyInt(),
              any(Supplier.class));
    }
  }

  @Test
  void 선점은_로그인한_사용자나_역할이_현재_소속과_다르면_멱등_결과도_돌려주지_않는다() {
    WorkAssignmentService service =
        new WorkAssignmentService(
            work,
            mock(WorkAssignmentEvents.class),
            officeLock,
            idempotent,
            publisher,
            mock(RecordScope.class),
            CLOCK);
    when(work.member(OFFICE, CALLER))
        .thenReturn(Optional.of(new Member(CALLER, 2L, "OWNER", "APPROVED")))
        .thenReturn(Optional.of(new Member(CALLER, 1L, "AGENT", "APPROVED")));

    for (int attempt = 0; attempt < 2; attempt++) {
      Throwable thrown = catchThrowable(() -> service.claim(owner, 3L, 1L, "same"));
      assertThat(thrown).isInstanceOf(BusinessException.class);
      assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN);
    }
    verify(work, never()).lock(anyLong(), any(), anyLong());
    org.mockito.Mockito.verifyNoInteractions(idempotent);
  }

  @Test
  void 재배정은_락_뒤에_호출자가_정지되었거나_보조원이면_행을_건드리지_않는다() {
    when(work.member(anyLong(), eq(CALLER)))
        .thenReturn(Optional.of(new Member(CALLER, 1L, "AGENT", "SUSPENDED")));
    WorkAssignmentService service =
        new WorkAssignmentService(
            work,
            mock(WorkAssignmentEvents.class),
            officeLock,
            idempotent,
            publisher,
            mock(RecordScope.class),
            CLOCK);

    Throwable thrown =
        catchThrowable(
            () ->
                service.reassign(
                    owner,
                    "k",
                    json(
                        "{\"toMembershipId\":22,\"items\":[{\"targetType\":\"TASK\",\"targetId\":3,\"version\":0}]}")));

    assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN);
    verify(work, never()).lock(anyLong(), any(), anyLong());
  }

  @Test
  void 일괄_재배정은_업무_행을_고객_행보다_먼저_잠가_기존_업무_수정과_순서가_같다() {
    when(work.member(anyLong(), eq(CALLER)))
        .thenReturn(Optional.of(new Member(CALLER, 1L, "OWNER", "APPROVED")));
    when(work.member(anyLong(), eq(22L)))
        .thenReturn(Optional.of(new Member(22L, 2L, "AGENT", "APPROVED")));
    when(work.lock(anyLong(), any(), anyLong()))
        .thenReturn(Optional.of(new WorkRepository.Target(CALLER, 1L, true, false)));
    when(idempotent.execute(
            any(),
            any(),
            any(),
            any(),
            any(),
            org.mockito.ArgumentMatchers.anyInt(),
            any(Supplier.class)))
        .thenAnswer(call -> ((Supplier<?>) call.getArgument(6)).get());
    WorkAssignmentService service =
        new WorkAssignmentService(
            work,
            mock(WorkAssignmentEvents.class),
            officeLock,
            idempotent,
            publisher,
            mock(RecordScope.class),
            CLOCK);

    service.reassign(
        owner,
        "k",
        json(
            "{\"toMembershipId\":22,\"items\":["
                + "{\"targetType\":\"PROPERTY\",\"targetId\":9,\"version\":1},"
                + "{\"targetType\":\"CUSTOMER\",\"targetId\":4,\"version\":1},"
                + "{\"targetType\":\"TASK\",\"targetId\":3,\"version\":1}]}"));

    InOrder order = inOrder(work);
    order.verify(work).lock(OFFICE, "TASK", 3L);
    order.verify(work).lock(OFFICE, "CUSTOMER", 4L);
    order.verify(work).lock(OFFICE, "PROPERTY", 9L);
  }

  @Test
  void 볼_수_없는_충돌_항목은_번호와_버전_없이_개수만_알린다() {
    when(work.member(anyLong(), eq(CALLER)))
        .thenReturn(Optional.of(new Member(CALLER, "AGENT", "APPROVED")));
    when(work.member(anyLong(), eq(22L)))
        .thenReturn(Optional.of(new Member(22L, "AGENT", "APPROVED")));
    when(work.lock(anyLong(), any(), anyLong()))
        .thenReturn(Optional.of(new WorkRepository.Target(CALLER, 9L, true, false)));
    when(idempotent.execute(
            any(),
            any(),
            any(),
            any(),
            any(),
            org.mockito.ArgumentMatchers.anyInt(),
            any(Supplier.class)))
        .thenAnswer(call -> ((Supplier<?>) call.getArgument(6)).get());
    RecordScope scope = mock(RecordScope.class);
    when(scope.visible(any(), eq(RecordScope.Target.TASK), any())).thenReturn(Set.of());
    when(scope.visible(any(), eq(RecordScope.Target.CUSTOMER), any())).thenReturn(Set.of(4L));
    WorkAssignmentService service =
        new WorkAssignmentService(
            work,
            mock(WorkAssignmentEvents.class),
            officeLock,
            idempotent,
            publisher,
            scope,
            CLOCK);

    Throwable thrown =
        catchThrowable(
            () ->
                service.reassign(
                    owner,
                    "k",
                    json(
                        "{\"toMembershipId\":22,\"items\":["
                            + "{\"targetType\":\"CUSTOMER\",\"targetId\":4,\"version\":1},"
                            + "{\"targetType\":\"TASK\",\"targetId\":3,\"version\":1}]}")));

    BusinessException refused = (BusinessException) thrown;
    assertThat(refused.getErrorCode()).isEqualTo(ErrorCode.VERSION_CONFLICT);
    assertThat(refused.getDetails())
        .containsEntry("hiddenConflictCount", 1)
        .containsEntry("conflicts", List.of(new ConflictItem("CUSTOMER", 4L, "VERSION_CONFLICT")))
        .doesNotContainKey("currentVersion");
  }
}
