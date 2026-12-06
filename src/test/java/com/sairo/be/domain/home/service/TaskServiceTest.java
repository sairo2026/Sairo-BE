package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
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
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.PageQuery;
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
  private final TaskService service =
      new TaskService(repository, assignments, Clock.fixed(NOW, ZoneOffset.UTC));
  private final StaffPrincipal deputy =
      new StaffPrincipal(1L, DEPUTY_MEMBER, OFFICE, "보조원", StaffRole.DEPUTY);
  private final StaffPrincipal agent =
      new StaffPrincipal(2L, AGENT_MEMBER, OFFICE, "중개사", StaffRole.AGENT);

  @BeforeEach
  void setUp() {
    when(repository.isApprovedMember(eq(OFFICE), anyLong())).thenReturn(true);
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
        1L);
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
  void 보조원의_목록은_담당_범위로_이름을_가리고_중개사의_목록은_가리지_않는다() {
    when(repository.count(any())).thenReturn(0L);
    when(repository.list(any(), anyInt(), anyLong())).thenReturn(List.of());
    ArgumentCaptor<ListFilter> filters = ArgumentCaptor.forClass(ListFilter.class);

    service.list(deputy, null, null, PageQuery.of(0, 25));
    service.list(agent, null, null, PageQuery.of(0, 25));

    verify(repository, times(2)).list(filters.capture(), anyInt(), anyLong());
    assertThat(filters.getAllValues().get(0).assistantMembershipId()).isEqualTo(DEPUTY_MEMBER);
    assertThat(filters.getAllValues().get(1).assistantMembershipId()).isNull();
  }
}
