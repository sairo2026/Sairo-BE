package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.home.repository.TaskRepository;
import com.sairo.be.domain.home.repository.TaskRepository.ListFilter;
import com.sairo.be.domain.home.repository.TaskRepository.TaskRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.AssistantAssignments;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TaskKinds;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class TaskServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-06T00:00:00Z");
  private static final long OFFICE = 10L;
  private static final long DEPUTY_MEMBER = 21L;
  private static final long AGENT_MEMBER = 22L;
  private static final long CUSTOMER = 300L;
  private static final long PROPERTY = 400L;
  private static final long TASK = 77L;

  private final TaskRepository repository = mock(TaskRepository.class);
  private final AssistantAssignments assignments = mock(AssistantAssignments.class);
  private final NotificationPublisher publisher = mock(NotificationPublisher.class);
  private final OfficeMembershipLock officeLock = mock(OfficeMembershipLock.class);
  private final TaskService service = service(false);
  private final StaffPrincipal deputy =
      new StaffPrincipal(1L, DEPUTY_MEMBER, OFFICE, "보조원", StaffRole.DEPUTY);
  private final StaffPrincipal agent =
      new StaffPrincipal(2L, AGENT_MEMBER, OFFICE, "중개사", StaffRole.AGENT);

  private TaskService service(boolean storedViews) {
    return new TaskService(
        repository,
        assignments,
        publisher,
        officeLock,
        mock(WorkAssignmentEvents.class),
        mock(MemberDisplayNames.class),
        new TaskKinds(false),
        Clock.fixed(NOW, ZoneOffset.UTC),
        storedViews);
  }

  @BeforeEach
  void setUp() {
    when(repository.isApprovedMember(eq(OFFICE), anyLong())).thenReturn(true);
    when(repository.isApprovedMemberWithRole(eq(OFFICE), anyLong(), anyString())).thenReturn(true);
    when(repository.isActiveCustomer(OFFICE, CUSTOMER)).thenReturn(true);
    when(repository.isActiveProperty(OFFICE, PROPERTY)).thenReturn(true);
    when(repository.insert(eq(OFFICE), any(), anyString(), isNull(), any())).thenReturn(TASK);
    when(repository.find(eq(OFFICE), eq(TASK))).thenReturn(Optional.of(task(DEPUTY_MEMBER)));
  }

  private static TaskRow task(long assignee) {
    return new TaskRow(
        TASK,
        OFFICE,
        "업무",
        assignee,
        LocalDate.of(2026, 12, 7),
        null,
        null,
        null,
        null,
        "TODO",
        "MANUAL",
        null,
        null,
        NOW,
        NOW,
        1L,
        null,
        2);
  }

  private static JsonNode body(long assignee, String extra) {
    return JsonMapper.builder()
        .build()
        .readTree(
            "{\"title\":\"업무\",\"assigneeMembershipId\":"
                + assignee
                + ",\"dueDate\":\"2026-12-07\""
                + extra
                + "}");
  }

  private static String rejectedField(Runnable call) {
    BusinessException error = catchThrowableOfType(BusinessException.class, call::run);
    assertThat(error).isNotNull();
    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
    return error.getFieldErrors().getFirst().field();
  }

  @Test
  void 보조원은_담당하지_않은_고객을_업무에_연결할_수_없다() {
    when(assignments.isAssignedCustomer(OFFICE, DEPUTY_MEMBER, CUSTOMER)).thenReturn(false);

    String field =
        rejectedField(
            () ->
                service.create(deputy, body(DEPUTY_MEMBER, ",\"relatedCustomerId\":" + CUSTOMER)));

    assertThat(field).isEqualTo("relatedCustomerId");
    verify(repository, never()).insert(anyLong(), any(), anyString(), any(), any());
  }

  @Test
  void 보조원은_담당하지_않은_매물을_업무에_연결할_수_없다() {
    when(assignments.isAssignedProperty(OFFICE, DEPUTY_MEMBER, PROPERTY)).thenReturn(false);

    String field =
        rejectedField(
            () ->
                service.create(deputy, body(DEPUTY_MEMBER, ",\"relatedPropertyId\":" + PROPERTY)));

    assertThat(field).isEqualTo("relatedPropertyId");
    verify(repository, never()).insert(anyLong(), any(), anyString(), any(), any());
  }

  @Test
  void 보조원에게는_없는_고객과_담당하지_않은_고객이_같은_오류다() {
    when(repository.isActiveCustomer(OFFICE, 999L)).thenReturn(false);
    when(assignments.isAssignedCustomer(OFFICE, DEPUTY_MEMBER, CUSTOMER)).thenReturn(false);

    BusinessException missing =
        catchThrowableOfType(
            BusinessException.class,
            () -> service.create(deputy, body(DEPUTY_MEMBER, ",\"relatedCustomerId\":999")));
    BusinessException unassigned =
        catchThrowableOfType(
            BusinessException.class,
            () ->
                service.create(deputy, body(DEPUTY_MEMBER, ",\"relatedCustomerId\":" + CUSTOMER)));

    assertThat(missing.getFieldErrors()).isEqualTo(unassigned.getFieldErrors());
  }

  @Test
  void 보조원은_담당_조율의_고객과_매물은_연결할_수_있다() {
    when(assignments.isAssignedCustomer(OFFICE, DEPUTY_MEMBER, CUSTOMER)).thenReturn(true);
    when(assignments.isAssignedProperty(OFFICE, DEPUTY_MEMBER, PROPERTY)).thenReturn(true);

    service.create(
        deputy,
        body(
            DEPUTY_MEMBER,
            ",\"relatedCustomerId\":" + CUSTOMER + ",\"relatedPropertyId\":" + PROPERTY));

    verify(repository).insert(eq(OFFICE), any(), eq("MANUAL"), isNull(), eq(NOW));
  }

  @Test
  void 중개사는_같은_사무소의_고객과_매물을_담당_여부와_관계없이_연결한다() {
    when(repository.find(eq(OFFICE), eq(TASK))).thenReturn(Optional.of(task(AGENT_MEMBER)));

    service.create(
        agent,
        body(
            AGENT_MEMBER,
            ",\"relatedCustomerId\":" + CUSTOMER + ",\"relatedPropertyId\":" + PROPERTY));

    verify(repository).insert(eq(OFFICE), any(), eq("MANUAL"), isNull(), eq(NOW));
    verifyNoInteractions(assignments);
  }

  @Test
  void 보조원은_수정으로도_담당하지_않은_고객을_새로_연결할_수_없다() {
    when(repository.lock(OFFICE, TASK)).thenReturn(Optional.of(task(DEPUTY_MEMBER)));
    when(assignments.isAssignedCustomer(OFFICE, DEPUTY_MEMBER, CUSTOMER)).thenReturn(false);

    String field =
        rejectedField(
            () ->
                service.update(
                    deputy,
                    TASK,
                    1L,
                    JsonMapper.builder()
                        .build()
                        .readTree("{\"relatedCustomerId\":" + CUSTOMER + "}")));

    assertThat(field).isEqualTo("relatedCustomerId");
    verify(repository, never()).update(anyLong(), any(), any());
  }

  @Test
  void 저장된_구분은_켠_서버에서_모두_채워진_사무소에만_쓴다() {
    when(repository.list(any(), anyInt(), anyLong(), anyBoolean())).thenReturn(List.of());

    service(false).list(agent, null, null, PageQuery.of(0, 25));
    verify(repository, never()).viewsReady(anyLong());
    verify(repository).list(any(), anyInt(), anyLong(), eq(false));

    service(true).list(agent, null, null, PageQuery.of(0, 25));
    verify(repository, times(2)).list(any(), anyInt(), anyLong(), eq(false));

    when(repository.viewsReady(OFFICE)).thenReturn(true);
    service(true).list(agent, null, null, PageQuery.of(0, 25));
    verify(repository).list(any(), anyInt(), anyLong(), eq(true));
    verify(repository).count(any(), eq(true));
  }

  @Test
  void 보조원의_목록은_담당_범위로_이름을_가리고_중개사의_목록은_가리지_않는다() {
    when(repository.count(any(), anyBoolean())).thenReturn(0L);
    when(repository.list(any(), anyInt(), anyLong(), anyBoolean())).thenReturn(List.of());
    ArgumentCaptor<ListFilter> filters = ArgumentCaptor.forClass(ListFilter.class);

    service.list(deputy, null, null, PageQuery.of(0, 25));
    service.list(agent, null, null, PageQuery.of(0, 25));

    verify(repository, times(2)).list(filters.capture(), anyInt(), anyLong(), anyBoolean());
    assertThat(filters.getAllValues().get(0).assistantMembershipId()).isEqualTo(DEPUTY_MEMBER);
    assertThat(filters.getAllValues().get(1).assistantMembershipId()).isNull();
    assertThat(filters.getAllValues().get(0).sharedViewer()).isNull();
    assertThat(filters.getAllValues().get(1).sharedViewer()).isEqualTo(AGENT_MEMBER);
  }

  @Test
  void 보조원이_다른_구성원의_참여_여부로_공유_업무를_거르면_거부한다() {
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                service.list(
                    deputy,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "SHARED",
                    DEPUTY_MEMBER + 1,
                    PageQuery.of(0, 25)))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);
    verify(repository, never()).count(any());
  }

  private static JsonNode patch(String json) {
    return JsonMapper.builder().build().readTree(json);
  }

  @Test
  void 다른_구성원에게_업무를_배정하면_그_구성원에게_담당_변경_알림을_남긴다() {
    service.create(agent, body(DEPUTY_MEMBER, ""));

    ArgumentCaptor<Notice> notice = ArgumentCaptor.forClass(Notice.class);
    verify(publisher).publishToMembership(eq(DEPUTY_MEMBER), notice.capture());
    assertThat(notice.getValue().officeId()).isEqualTo(OFFICE);
    assertThat(notice.getValue().type()).isEqualTo("ASSIGNEE_CHANGED");
    assertThat(notice.getValue().targetType()).isEqualTo("NONE");
    assertThat(notice.getValue().targetId()).isNull();
    assertThat(notice.getValue().message()).isEqualTo(TaskService.ASSIGNED_MESSAGE);
  }

  @Test
  void 본인에게_업무를_배정하면_알림을_남기지_않는다() {
    when(repository.find(eq(OFFICE), eq(TASK))).thenReturn(Optional.of(task(AGENT_MEMBER)));

    service.create(agent, body(AGENT_MEMBER, ""));

    verifyNoInteractions(publisher);
  }

  @Test
  void 업무_생성은_사무소_잠금_뒤에_현재_역할이_달라진_호출자를_거부한다() {
    org.mockito.Mockito.doAnswer(
            invocation -> {
              when(repository.isApprovedMemberWithRole(
                      OFFICE, AGENT_MEMBER, StaffRole.AGENT.name()))
                  .thenReturn(false);
              return null;
            })
        .when(officeLock)
        .lockShared(OFFICE);

    BusinessException error =
        catchThrowableOfType(
            BusinessException.class, () -> service.create(agent, body(DEPUTY_MEMBER, "")));
    assertThat(error).isNotNull();
    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN);
    verify(repository, never()).insert(anyLong(), any(), anyString(), any(), any());
  }

  @Test
  void 업무_담당자를_다른_구성원으로_바꾸면_새_담당자에게만_알린다() {
    when(repository.lock(OFFICE, TASK)).thenReturn(Optional.of(task(AGENT_MEMBER)));

    service.update(agent, TASK, 1L, patch("{\"assigneeMembershipId\":" + DEPUTY_MEMBER + "}"));

    ArgumentCaptor<Notice> notice = ArgumentCaptor.forClass(Notice.class);
    verify(publisher).publishToMembership(eq(DEPUTY_MEMBER), notice.capture());
    assertThat(notice.getValue().message()).isEqualTo(TaskService.REASSIGNED_MESSAGE);
    verify(publisher, times(1)).publishToMembership(anyLong(), any());
  }

  @Test
  void 담당자를_그대로_두거나_본인으로_바꾸면_알림을_남기지_않는다() {
    when(repository.lock(OFFICE, TASK)).thenReturn(Optional.of(task(DEPUTY_MEMBER)));

    service.update(deputy, TASK, 1L, patch("{\"memo\":\"메모\"}"));
    service.update(deputy, TASK, 1L, patch("{\"assigneeMembershipId\":" + DEPUTY_MEMBER + "}"));
    service.update(agent, TASK, 1L, patch("{\"assigneeMembershipId\":" + AGENT_MEMBER + "}"));

    verifyNoInteractions(publisher);
  }

  @Test
  void 업무_수정이_거절되면_알림을_남기지_않는다() {
    when(repository.lock(OFFICE, TASK)).thenReturn(Optional.of(task(AGENT_MEMBER)));
    when(repository.isApprovedMember(OFFICE, 999L)).thenReturn(false);

    rejectedField(() -> service.update(agent, TASK, 1L, patch("{\"assigneeMembershipId\":999}")));

    verifyNoInteractions(publisher);
  }
}
