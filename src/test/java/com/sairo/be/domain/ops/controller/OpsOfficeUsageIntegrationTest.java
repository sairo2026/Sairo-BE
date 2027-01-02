package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.repository.OfficeUsageRepository;
import com.sairo.be.domain.ops.repository.OfficeUsageRepository.StoredCounts;
import com.sairo.be.domain.ops.repository.OfficeUsageStore;
import com.sairo.be.domain.ops.service.OfficeUsageScanService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.office-usage.enabled=true",
      "sairo.office-usage.customer-limit=5",
      "sairo.office-usage.task-limit=10",
      "sairo.office-usage.active-user-limit=2"
    })
class OpsOfficeUsageIntegrationTest extends OpsConsoleTestBase {

  private static final String PATH = "/api/ops/office-usage";

  @Autowired private OfficeUsageScanService scanService;
  @Autowired private OfficeUsageStore store;
  @Autowired private PostgreSQLContainer postgres;
  @Autowired private PlatformTransactionManager transactions;
  @MockitoSpyBean private OfficeUsageRepository repository;

  private Cookie ops;

  @BeforeEach
  void signInOperator() {
    ops = sessionOf(operator("운영", OperatorRole.OPS));
  }

  private void customers(TestData.Staff staff, int active, int archived) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, deleted_at) SELECT ?, '합성 고객 ' || g, ?, 'test', 'test',"
            + " current_date + 30, CASE WHEN g > ? THEN now() END FROM generate_series(1, ?) g",
        staff.office().getId(),
        staff.membership().getId(),
        active,
        active + archived);
  }

  private long properties(TestData.Staff staff, int active, int archived) {
    jdbcTemplate.update(
        "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
            + " managing_membership_id, registration_stage, deleted_at) SELECT ?, (SELECT min(id)"
            + " FROM property_category), '합성 매물 ' || g, '가상시', 'VACANT', ?, 'ACTIVE',"
            + " CASE WHEN g > ? THEN now() END FROM generate_series(1, ?) g",
        staff.office().getId(),
        staff.membership().getId(),
        active,
        active + archived);
    return jdbcTemplate.queryForObject(
        "SELECT min(id) FROM property WHERE office_id = ?", Long.class, staff.office().getId());
  }

  private void tasks(TestData.Staff staff, int count) {
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date) SELECT ?, '합성"
            + " 업무', ?, current_date FROM generate_series(1, ?)",
        staff.office().getId(),
        staff.membership().getId(),
        count);
  }

  private void contracts(TestData.Staff staff, long property, int count) {
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id) SELECT ?,"
            + " ?, 'SALE', ? FROM generate_series(1, ?)",
        staff.office().getId(),
        property,
        staff.membership().getId(),
        count);
  }

  private TestData.Staff colleague(TestData.Staff owner) {
    return new TestData(appUserRepository, officeRepository, officeMembershipRepository)
        .approvedStaffIn(
            owner.office(),
            appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()),
            OfficeMembershipRole.AGENT);
  }

  private void used(StaffPrincipal principal, Duration ago) {
    Instant at = Instant.now().minus(ago);
    sessions.createMemberSession(principal, at, at);
  }

  private String path(TestData.Staff staff) {
    return PATH + "/" + staff.office().getId();
  }

  @Test
  void 하루_한_번_센_건수를_조회하고_조회할_때는_다시_세지_않는다() throws Exception {
    TestData.Staff office = staff(OfficeMembershipRole.OWNER);
    TestData.Staff other = staff(OfficeMembershipRole.OWNER);
    customers(office, 3, 2);
    contracts(office, properties(office, 2, 1), 2);
    tasks(office, 4);
    customers(other, 1, 0);

    mockMvc
        .perform(get(path(office)).cookie(ops))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.countedAt").doesNotExist())
        .andExpect(jsonPath("$.items[0].level").value("NOT_COUNTED"));

    assertThat(scanService.runScheduled()).isTrue();
    clearInvocations(repository);
    customers(office, 1, 0);

    mockMvc
        .perform(get(path(office)).cookie(ops))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.officeId").value(office.office().getId()))
        .andExpect(jsonPath("$.internalTest").value(false))
        .andExpect(jsonPath("$.countedAt").exists())
        .andExpect(jsonPath("$.warning").value(false))
        .andExpect(jsonPath("$.items", hasSize(5)))
        .andExpect(jsonPath("$.items[0].kind").value("CUSTOMER"))
        .andExpect(jsonPath("$.items[0].used").value(3))
        .andExpect(jsonPath("$.items[0].archived").value(2))
        .andExpect(jsonPath("$.items[0].limit").value(5))
        .andExpect(jsonPath("$.items[0].level").value("NORMAL"))
        .andExpect(jsonPath("$.items[1].kind").value("PROPERTY"))
        .andExpect(jsonPath("$.items[1].used").value(2))
        .andExpect(jsonPath("$.items[1].archived").value(1))
        .andExpect(jsonPath("$.items[1].level").value("NO_LIMIT"))
        .andExpect(jsonPath("$.items[2].used").value(4))
        .andExpect(jsonPath("$.items[3].used").value(2))
        .andExpect(jsonPath("$.items[4].kind").value("ACTIVE_USER"))
        .andExpect(jsonPath("$.items[4].used").value(0));
    mockMvc.perform(get(PATH).cookie(ops)).andExpect(status().isOk());

    assertThat(scanService.runScheduled()).isFalse();
    verify(repository, never()).count(anyLong());
  }

  @Test
  void 가까운_사무소부터_보이고_경고만_고르면_나머지는_빠진다() throws Exception {
    TestData.Staff normal = staff(OfficeMembershipRole.OWNER);
    TestData.Staff near = staff(OfficeMembershipRole.OWNER);
    TestData.Staff over = staff(OfficeMembershipRole.OWNER);
    customers(normal, 1, 9);
    customers(near, 4, 0);
    customers(over, 6, 0);
    scanService.runScheduled();

    mockMvc
        .perform(get(PATH).cookie(ops))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(3))
        .andExpect(jsonPath("$.items[0].officeId").value(over.office().getId()))
        .andExpect(jsonPath("$.items[0].items[0].level").value("OVER"))
        .andExpect(jsonPath("$.items[1].officeId").value(near.office().getId()))
        .andExpect(jsonPath("$.items[1].items[0].level").value("NEAR"))
        .andExpect(jsonPath("$.items[2].officeId").value(normal.office().getId()))
        .andExpect(jsonPath("$.items[2].warning").value(false));
    mockMvc
        .perform(get(PATH + "?warningOnly=true").cookie(ops))
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.items[0].warning").value(true))
        .andExpect(jsonPath("$.items[1].warning").value(true));
    mockMvc
        .perform(get(PATH + "?page=1").cookie(ops))
        .andExpect(jsonPath("$.totalElements").value(3))
        .andExpect(jsonPath("$.items", hasSize(0)));
  }

  @Test
  void 동시에_쓰는_인원은_최근에_쓴_그_사무소_승인_구성원만_한_번씩_센다() throws Exception {
    TestData.Staff owner = staff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = colleague(owner);
    TestData.Staff idle = colleague(owner);
    TestData.Staff suspended = colleague(owner);
    TestData.Staff moved = colleague(owner);
    TestData.Staff elsewhere = staff(OfficeMembershipRole.OWNER);
    used(owner.principal(), Duration.ZERO);
    used(owner.principal(), Duration.ofMinutes(1));
    used(agent.principal(), Duration.ofMinutes(9));
    used(idle.principal(), Duration.ofMinutes(11));
    used(suspended.principal(), Duration.ZERO);
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED', suspended_at = now(),"
            + " suspension_reason = '시험' WHERE id = ?",
        suspended.membership().getId());
    used(
        new StaffPrincipal(
            moved.user().getId(),
            elsewhere.membership().getId(),
            elsewhere.office().getId(),
            "이전 세션",
            elsewhere.principal().role()),
        Duration.ZERO);
    used(elsewhere.principal(), Duration.ZERO);

    mockMvc
        .perform(get(path(owner)).cookie(ops))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[4].used").value(2))
        .andExpect(jsonPath("$.items[4].level").value("NEAR"))
        .andExpect(jsonPath("$.warning").value(true))
        .andExpect(
            content()
                .string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("userId"))));
    mockMvc
        .perform(get(path(elsewhere)).cookie(ops))
        .andExpect(jsonPath("$.items[4].used").value(1))
        .andExpect(jsonPath("$.items[4].level").value("NORMAL"));
    mockMvc
        .perform(get(PATH + "?warningOnly=true").cookie(ops))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(owner.office().getId()))
        .andExpect(jsonPath("$.items[0].items[4].used").value(2));
  }

  @Test
  void 세지_못한_사무소는_이전_값을_두고_다음_차례에_그_사무소만_다시_센다() {
    long first = staff(OfficeMembershipRole.OWNER).office().getId();
    TestData.Staff slow = staff(OfficeMembershipRole.OWNER);
    long slowId = slow.office().getId();
    Instant yesterday = Instant.now().minus(Duration.ofDays(1));
    store.save(slowId, new StoredCounts(7, 0, 0, 0, 0, 0), yesterday);
    store.save(999_999_999L, new StoredCounts(1, 0, 0, 0, 0, 0), yesterday);
    customers(slow, 2, 0);
    doThrow(new QueryTimeoutException("시간 초과")).when(repository).count(slowId);

    assertThat(scanService.runScheduled()).isFalse();
    assertThat(store.find(first)).isPresent();
    assertThat(store.find(slowId).orElseThrow().counts().customers()).isEqualTo(7);
    assertThat(store.find(999_999_999L)).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT error_code FROM system_job_run WHERE job_name = ?",
                String.class,
                OfficeUsageScanService.JOB_NAME))
        .isEqualTo(OfficeUsageScanService.PARTIAL);

    clearInvocations(repository);
    doReturn(new StoredCounts(2, 0, 0, 0, 0, 0)).when(repository).count(slowId);
    assertThat(scanService.runScheduled()).isTrue();
    verify(repository, never()).count(eq(first));
    assertThat(store.find(slowId).orElseThrow().counts().customers()).isEqualTo(2);
  }

  @Test
  void 정한_값을_넘어도_저장을_막지_않는다() {
    TestData.Staff office = staff(OfficeMembershipRole.OWNER);
    customers(office, 6, 0);
    scanService.runScheduled();
    customers(office, 10, 0);

    assertThat(count("SELECT count(*) FROM customer WHERE office_id = ?", office.office().getId()))
        .isEqualTo(16);
  }

  @Test
  void 운영자만_볼_수_있고_경영조회_역할과_회원은_볼_수_없다() throws Exception {
    TestData.Staff office = staff(OfficeMembershipRole.OWNER);
    Cookie exec = sessionOf(operator("경영", OperatorRole.EXEC_VIEW));
    for (String path : List.of(PATH, path(office))) {
      assertError(mockMvc.perform(get(path)), ErrorCode.UNAUTHENTICATED);
      assertError(
          mockMvc.perform(get(path).cookie(memberSession(office))), ErrorCode.UNAUTHENTICATED);
      assertError(mockMvc.perform(get(path).cookie(exec)), ErrorCode.FORBIDDEN);
    }
    assertError(
        mockMvc.perform(get(PATH + "/999999999").cookie(ops)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(get(PATH + "?size=7").cookie(ops)), ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 운영_서버_역할의_권한만으로_세고_조회한다() throws Exception {
    TestData.Staff office = staff(OfficeMembershipRole.OWNER);
    long officeId = office.office().getId();
    customers(office, 2, 1);
    DeployedRoles roles = new DeployedRoles(postgres);
    try {
      roles.apply();
      new TransactionTemplate(transactions)
          .executeWithoutResult(
              status -> {
                status.setRollbackOnly();
                jdbcTemplate.execute("SET LOCAL ROLE " + DeployedRoles.OPERATOR);
                repository.limitTime(Duration.ofSeconds(10));
                assertThat(repository.officeIds()).contains(officeId);
                assertThat(repository.count(officeId))
                    .isEqualTo(new StoredCounts(2, 1, 0, 0, 0, 0));
                assertThat(repository.office(officeId)).isPresent();
                assertThat(repository.offices(List.of(officeId))).hasSize(1);
                assertThat(repository.officesWithMembers(1, 50)).contains(officeId);
                assertThat(repository.approvedUserIds(officeId))
                    .containsExactly(office.user().getId());
              });
    } finally {
      roles.remove();
    }
  }
}
