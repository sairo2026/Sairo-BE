package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.repository.ContractScheduleRepository;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository.NoticeTarget;
import com.sairo.be.domain.contract.service.ContractExpiryNoticeService;
import com.sairo.be.domain.contract.service.ContractScheduleNoticeService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.contract.notice-timing-enabled=true",
      "sairo.contract.followup-extended-enabled=true",
      "sairo.contract.followup-extended-from=2020-01-01"
    })
class ContractNoticeTimingIntegrationTest extends ContractIntegrationTestBase {

  private static final String BASE = "/api/offices/current/contract-notice-timings";
  private static final String LEGACY = "/api/offices/current/expiry-notice-policy";

  @Autowired private ContractExpiryNoticeService expiryNotices;
  @Autowired private ContractScheduleNoticeService scheduleNotices;

  @Autowired private ContractScheduleRepository schedules;
  @Autowired private PlatformTransactionManager transactionManager;

  private int sequence;

  private ResultActions set(String kind, String leadDays, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPutAs(BASE + "/" + kind, "{\"leadDays\":" + leadDays + "}", cookie, null));
  }

  private void changed(String kind, String leadDays) throws Exception {
    set(kind, leadDays, ownerCookie).andExpect(status().isOk());
  }

  private long contract(LocalDate start, LocalDate end) throws Exception {
    sequence++;
    return createJeonse(
        addressedProperty(ownerCookie, "일정 매물" + sequence, "서울시 마포구 합정동 " + (200 + sequence)),
        start,
        end);
  }

  private long endingIn(long days) throws Exception {
    return contract(today().minusDays(5), today().plusDays(days));
  }

  private void interim(long contractId, LocalDate date) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                "/api/contracts/" + contractId + "/payment-schedules",
                "{\"installmentType\":\"INTERIM\",\"sequenceNo\":1,\"scheduledDate\":\""
                    + date
                    + "\",\"scheduledAmount\":50000000}",
                ownerCookie))
        .andExpect(status().isCreated());
  }

  private long expiry(long contractId) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_EXPIRY' AND"
            + " target_id = ?",
        contractId);
  }

  private long scheduled(long contractId, String phrase) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_SCHEDULE_DUE' AND"
            + " target_id = ? AND message LIKE ?",
        contractId,
        "%" + phrase + "%");
  }

  @Test
  void 기본값은_지금_동작과_같고_법정_기한은_편의_알림과_따로_비워_보여_준다() throws Exception {
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    mockMvc
        .perform(authedGet(BASE, agent))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(
            jsonPath("$.items[*].kind")
                .value(contains("LEASE_EXPIRY", "INTERIM", "BALANCE", "MOVE_IN")))
        .andExpect(jsonPath("$.items[0].category").value("CONVENIENCE"))
        .andExpect(jsonPath("$.items[0].leadDays").value(contains(90, 30, 7)))
        .andExpect(jsonPath("$.items[0].custom").value(false))
        .andExpect(jsonPath("$.items[0].active").value(true))
        .andExpect(jsonPath("$.items[1].leadDays").value(contains(7, 1)))
        .andExpect(jsonPath("$.items[1].defaultLeadDays").value(contains(7, 1)))
        .andExpect(jsonPath("$.items[1].changedAt").value(nullValue()))
        .andExpect(jsonPath("$.statutoryDeadlines.length()").value(1))
        .andExpect(jsonPath("$.statutoryDeadlines[0].kind").value("LEASE_RENEWAL_NOTICE"))
        .andExpect(jsonPath("$.statutoryDeadlines[0].category").value("STATUTORY"))
        .andExpect(jsonPath("$.statutoryDeadlines[0].configurable").value(false))
        .andExpect(jsonPath("$.statutoryDeadlines[0].basisDefined").value(false))
        .andExpect(jsonPath("$.statutoryDeadlines[0].leadDays").value(nullValue()));

    long near = endingIn(20);
    long far = endingIn(91);
    long moving = contract(today().plusDays(7), today().plusYears(2));
    long later = contract(today().plusDays(8), today().plusYears(2));
    expiryNotices.publishDue();
    scheduleNotices.publishDue();
    assertThat(expiry(near)).isEqualTo(1);
    assertThat(expiry(far)).isZero();
    assertThat(scheduled(moving, "입주 예정일이 7일")).isEqualTo(1);
    assertThat(scheduled(moving, "잔금 예정일이 7일")).isEqualTo(1);
    assertThat(scheduled(later, "")).isZero();
  }

  @Test
  void 만기_시점을_바꾸면_지나간_단계는_보내지_않고_다음_단계부터_한_번_보낸다() throws Exception {
    long id = endingIn(40);
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(1);

    changed("LEASE_EXPIRY", "[60,30,7]");
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE contract SET lease_end_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(30)),
        id);
    expiryNotices.publishDue();
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(2);

    long created = endingIn(40);
    expiryNotices.publishDue();
    expiryNotices.publishDue();
    assertThat(expiry(created)).isEqualTo(1);
  }

  @Test
  void 기본값을_그대로_저장하면_바꾼_것으로_보지_않아_아직_보내지_않은_단계를_보낸다() throws Exception {
    long ending = endingIn(20);
    long moving = contract(today().plusDays(5), today().plusYears(2));
    interim(moving, today().plusDays(3));
    changed("LEASE_EXPIRY", "[90,30,7]");
    changed("INTERIM", "[1,7]");
    changed("BALANCE", "[7,1]");
    changed("MOVE_IN", "[7,1]");

    expiryNotices.publishDue();
    scheduleNotices.publishDue();

    assertThat(expiry(ending)).isEqualTo(1);
    assertThat(scheduled(moving, "")).isEqualTo(3);
    assertThat(
            longValue("SELECT count(*) FROM contract_notice_timing WHERE office_id = ?", officeId))
        .isZero();
  }

  @Test
  void 바꾼_뒤에_정정한_계약은_새_날짜의_현재_단계를_한_번_받는다() throws Exception {
    long id = endingIn(40);
    changed("LEASE_EXPIRY", "[60]");
    expiryNotices.publishDue();
    assertThat(expiry(id)).isZero();

    jdbcTemplate.update(
        "UPDATE contract_revision SET recorded_at = now() + interval '1 second' WHERE contract_id"
            + " = ?",
        id);
    expiryNotices.publishDue();
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(1);
  }

  @Test
  void 이름만_정정하면_지나간_단계를_다시_보내지_않고_만기일을_정정하면_보낸다() throws Exception {
    long id = endingIn(40);
    changed("LEASE_EXPIRY", "[60]");
    ObjectNode names = correctionOf(id);
    ((ObjectNode) names.get("buyerTenantParties").get(0)).put("name", "이정정");
    correct(id, names);
    expiryNotices.publishDue();
    assertThat(expiry(id)).isZero();

    ObjectNode dates = correctionOf(id);
    dates.put("leaseEndDate", today().plusDays(35).toString());
    correct(id, dates);
    expiryNotices.publishDue();
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(1);
  }

  @Test
  void 입주일만_정정하면_지나간_입주_단계만_다시_보낸다() throws Exception {
    long id = contract(today().plusDays(20), today().plusYears(2));
    changed("BALANCE", "[30]");
    changed("MOVE_IN", "[30]");
    ObjectNode body = correctionOf(id);
    body.put("leaseStartDate", today().plusDays(21).toString());
    correct(id, body);

    scheduleNotices.publishDue();

    assertThat(scheduled(id, "입주 예정일이 21일")).isEqualTo(1);
    assertThat(scheduled(id, "잔금 예정일")).isZero();
  }

  private void correct(long contractId, ObjectNode body) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                    "/api/contracts/" + contractId + "/corrections", body.toString(), ownerCookie)
                .header("If-Match", contractVersion(contractId)))
        .andExpect(status().isCreated());
  }

  @Test
  void 배치가_도는_중에_알림을_끄면_보내지_않는다() throws Exception {
    long id = contract(today().plusDays(20), today().plusYears(2));
    interim(id, today().plusDays(5));
    TransactionTemplate separate = new TransactionTemplate(transactionManager);
    separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> published =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    tx.setRollbackOnly();
                    jdbcTemplate.update(
                        "INSERT INTO system_job_run (job_name, office_id, idempotency_key, status,"
                            + " scheduled_at) VALUES ('contract-schedule-notice', ?, ?,"
                            + " 'RUNNING', now())",
                        officeId,
                        "contract-schedule-notice:"
                            + id
                            + ":INTERIM:1:"
                            + today().plusDays(5)
                            + ":D7");
                    Future<Integer> submitted = pool.submit(() -> scheduleNotices.publishDue());
                    assertThat(waitsForUs(submitted)).isTrue();
                    separate.executeWithoutResult(
                        inner -> {
                          try {
                            changed("INTERIM", "[]");
                          } catch (Exception e) {
                            throw new IllegalStateException(e);
                          }
                        });
                    return submitted;
                  });
      assertThat(published.get(60, TimeUnit.SECONDS)).isZero();
    } finally {
      pool.shutdownNow();
    }
    assertThat(scheduled(id, "")).isZero();
    assertThat(
            text(
                "SELECT status || ' ' || error_code FROM system_job_run WHERE"
                    + " idempotency_key LIKE ?",
                "contract-schedule-notice:" + id + ":INTERIM:%"))
        .isEqualTo("FAILED SETTING_CHANGED");
  }

  private boolean waitsForUs(Future<?> other) {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting && !other.isDone(); i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND"
                      + " pg_backend_pid() = ANY (pg_blocking_pids(pid)))",
                  Boolean.class));
    }
    return waiting;
  }

  @Test
  void 긴_기간을_고른_사무소가_있어도_다른_사무소의_먼_계약은_읽어_오지_않는다() throws Exception {
    long mine = contract(today().plusDays(60), today().plusYears(2));
    TestData.Staff other = newStaff(OfficeMembershipRole.OWNER);
    Cookie otherCookie = cookieOf(other);
    long far =
        create(
                addressedProperty(otherCookie, "다른 매물", "서울시 마포구 합정동 900"),
                jeonse(
                    other.membership().getId(),
                    today(),
                    today().plusDays(60),
                    today().plusYears(2),
                    ""),
                otherCookie)
            .get("contractId")
            .longValue();
    changed("MOVE_IN", "[90]");

    assertThat(schedules.noticeTargets(mine - 1, far, today(), true, 7))
        .extracting(NoticeTarget::contractId, NoticeTarget::kind)
        .containsExactly(tuple(mine, "MOVE_IN"));
  }

  @Test
  void 한_쪽을_읽을_때_그_쪽의_계약과_대금만_읽는다() throws Exception {
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      long id = contract(today().plusDays(5), today().plusYears(2));
      interim(id, today().plusDays(3));
      ids.add(id);
    }
    long last = ids.get(2);

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            tx -> {
              jdbcTemplate.execute("SET LOCAL enable_seqscan = off");
              assertThat(schedules.pageEnd(ids.get(0) - 1, 3)).contains(last);
              Map<String, Long> before = rowsRead();
              assertThat(schedules.noticeTargets(ids.get(0) - 1, last, today(), true, 7))
                  .hasSize(9);
              assertThat(schedules.workTargets(ids.get(0) - 1, last, today())).isEmpty();
              Map<String, Long> after = rowsRead();
              assertThat(after.get("contract") - before.get("contract")).isBetween(3L, 6L);
              assertThat(
                      after.get("contract_payment_schedule")
                          - before.get("contract_payment_schedule"))
                  .isBetween(6L, 9L);
              assertThat(after.get("task") - before.get("task")).isBetween(9L, 12L);
            });
  }

  private Map<String, Long> rowsRead() {
    Map<String, Long> rows = new HashMap<>();
    jdbcTemplate.query(
        "SELECT relname, seq_tup_read + COALESCE(idx_tup_fetch, 0) FROM"
            + " pg_stat_xact_user_tables",
        rs -> {
          rows.put(rs.getString(1), rs.getLong(2));
        });
    return rows;
  }

  @Test
  void 월말_일정도_남은_날짜를_그대로_세고_지난_날짜는_보내지_않는다() throws Exception {
    long id = contract(today().plusDays(5), today().plusYears(2));
    LocalDate monthEnd = YearMonth.from(today()).plusMonths(2).atEndOfMonth();
    jdbcTemplate.update(
        "UPDATE contract SET lease_start_date = ?, balance_due_date = ? WHERE id = ?",
        Date.valueOf(monthEnd),
        Date.valueOf(monthEnd.plusDays(1)),
        id);

    assertThat(kinds(id, monthEnd.minusDays(8))).isEmpty();
    assertThat(kinds(id, monthEnd.minusDays(7))).containsExactly("MOVE_IN");
    assertThat(kinds(id, monthEnd.minusDays(6))).containsExactly("BALANCE", "MOVE_IN");
    assertThat(kinds(id, monthEnd)).containsExactly("BALANCE", "MOVE_IN");
    assertThat(kinds(id, monthEnd.plusDays(1))).containsExactly("BALANCE");
    assertThat(kinds(id, monthEnd.plusDays(2))).isEmpty();
  }

  private List<String> kinds(long contractId, LocalDate day) {
    return schedules.noticeTargets(contractId - 1, contractId, day, true, 7).stream()
        .map(NoticeTarget::kind)
        .toList();
  }

  @Test
  void 중도금_잔금_입주는_종류마다_따로_끄고_옮긴다() throws Exception {
    long before = contract(today().plusDays(10), today().plusYears(2));
    interim(before, today().plusDays(5));
    changed("BALANCE", "[3,14]");
    changed("INTERIM", "[]");
    mockMvc
        .perform(authedGet(BASE, ownerCookie))
        .andExpect(jsonPath("$.items[1].leadDays.length()").value(0))
        .andExpect(jsonPath("$.items[1].active").value(false))
        .andExpect(jsonPath("$.items[1].custom").value(true))
        .andExpect(jsonPath("$.items[2].leadDays").value(contains(14, 3)))
        .andExpect(jsonPath("$.items[3].custom").value(false));

    assertThat(scheduleNotices.publishDue()).isZero();

    long after = contract(today().plusDays(10), today().plusYears(2));
    interim(after, today().plusDays(5));
    assertThat(scheduleNotices.publishDue()).isEqualTo(1);
    assertThat(scheduleNotices.publishDue()).isZero();
    assertThat(scheduled(after, "잔금 예정일이 10일")).isEqualTo(1);
    assertThat(scheduled(before, "")).isZero();
  }

  @Test
  void 설정을_되돌렸다가_다시_바꿔도_같은_단계는_한_번만_간다() throws Exception {
    long id = contract(today().plusDays(10), today().plusYears(2));
    changed("MOVE_IN", "[10]");
    assertThat(scheduleNotices.publishDue()).isEqualTo(1);
    changed("MOVE_IN", "null");
    assertThat(scheduleNotices.publishDue()).isZero();
    changed("MOVE_IN", "[10]");
    assertThat(scheduleNotices.publishDue()).isZero();
    assertThat(scheduled(id, "입주 예정일")).isEqualTo(1);
  }

  @Test
  void 만기_설정은_기존_주소와_같은_값이고_같은_값을_다시_보내면_변경_시각이_그대로다() throws Exception {
    long id = endingIn(40);
    mockMvc
        .perform(jsonPutAs(LEGACY, "{\"leadDays\":[50]}", ownerCookie, null))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet(BASE, ownerCookie))
        .andExpect(jsonPath("$.items[0].leadDays").value(contains(50)))
        .andExpect(jsonPath("$.items[0].custom").value(true));
    expiryNotices.publishDue();
    assertThat(expiry(id)).isZero();

    String changedAt = changedAt("LEASE_EXPIRY");
    changed("LEASE_EXPIRY", "[50]");
    assertThat(changedAt("LEASE_EXPIRY")).isEqualTo(changedAt);
    changed("LEASE_EXPIRY", "[45]");
    mockMvc
        .perform(authedGet(LEGACY, ownerCookie))
        .andExpect(jsonPath("$.leadDays").value(contains(45)));
    changed("LEASE_EXPIRY", "null");
    mockMvc.perform(authedGet(LEGACY, ownerCookie)).andExpect(jsonPath("$.custom").value(false));
  }

  private String changedAt(String kind) {
    return text(
        "SELECT changed_at::text FROM contract_notice_timing WHERE office_id = ? AND notice_kind ="
            + " ?",
        officeId,
        kind);
  }

  @Test
  void 법정_기한과_잘못된_값과_권한_없는_변경은_거절하고_다른_사무소에는_영향이_없다() throws Exception {
    assertFieldError(set("LEASE_RENEWAL_NOTICE", "[30]", ownerCookie), "kind", "NOT_ALLOWED");
    assertFieldError(set("LEASE_RENEWAL_NOTICE", "[]", ownerCookie), "kind", "NOT_ALLOWED");
    assertFieldError(set("UNKNOWN", "[30]", ownerCookie), "kind", "NOT_ALLOWED");
    assertFieldError(set("LEASE_EXPIRY", "[]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("LEASE_EXPIRY", "[366]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("BALANCE", "[91]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("BALANCE", "[0]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("BALANCE", "[1,2,3,4,5,6,7]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("BALANCE", "[7,7]", ownerCookie), "leadDays", "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(jsonPutAs(BASE + "/BALANCE", "{}", ownerCookie, null)),
        "leadDays",
        "REQUIRED");
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    assertError(set("BALANCE", "[5]", agent), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(BASE, deputy)), ErrorCode.FORBIDDEN);
    assertThat(longValue("SELECT count(*) FROM contract_notice_timing")).isZero();

    changed("BALANCE", "[5]");
    mockMvc
        .perform(authedGet(BASE, cookieOf(newStaff(OfficeMembershipRole.OWNER))))
        .andExpect(jsonPath("$.items[2].custom").value(false));
  }
}
