package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.repository.OpsPrivacyOpsRepository;
import com.sairo.be.domain.ops.service.GuestIntakeDeadlineScanService;
import com.sairo.be.domain.ops.service.GuestPrivacyFollowupService;
import com.sairo.be.domain.ops.service.GuestPrivacyFollowupService.PostponementEvidence;
import com.sairo.be.global.config.SessionCookieConfig;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.DeskIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.privacy.guest-consent.enabled=true",
      "sairo.privacy.guest-followup.enabled=true",
      "sairo.privacy.guest-consent.subject-hmac-secret=guest-consent-test-subject-secret-0123456789"
    })
class GuestPrivacyRightsIntegrationTest extends DeskIntegrationTestBase {

  private static final String URL = "/api/public/privacy-intakes";
  @Autowired private GuestPrivacyFollowupService followup;
  @Autowired private GuestIntakeDeadlineScanService deadlineScan;
  @Autowired private OpsPrivacyOpsRepository opsPrivacyRequests;

  private record Links(TestData.Staff owner, String customerToken, String approverToken) {}

  private record NoticeOperator(long id, Cookie cookie) {}

  private NoticeOperator noticeOperator(OperatorRole role) {
    String name = "권리 요청 시험 " + role.name();
    long id =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO operator_account
              (kakao_provider_key, name, status, mfa_enabled, totp_secret_encrypted)
            VALUES (?, ?, 'ACTIVE', true, 'unused-fixture') RETURNING id
            """,
            Long.class,
            "guest-notice-test-" + role.name(),
            name);
    jdbcTemplate.update(
        "INSERT INTO operator_role_assignment (operator_account_id, role) VALUES (?, ?)",
        id,
        role.name());
    Instant now = Instant.now();
    String session =
        sessions.createOperatorSession(new OperatorPrincipal(id, name, List.of(role)), now, now);
    String encoded = Base64.getEncoder().encodeToString(session.getBytes(StandardCharsets.UTF_8));
    return new NoticeOperator(id, new Cookie(SessionCookieConfig.OPERATOR_COOKIE_NAME, encoded));
  }

  private Links links() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "이권리");
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(
                cookie,
                customer,
                null,
                start,
                start.plusDays(10),
                newProperty(cookie),
                newProperty(cookie))
            .get("coordinationId")
            .longValue();
    String customerToken = issueToken(cookie, coordinationId);
    long propertyId = newProperty(cookie);
    long approvalId = registerApproval(cookie, propertyId, null, 1, 30);
    return new Links(owner, customerToken, issueApproverToken(cookie, propertyId, approvalId));
  }

  private static String body(String kind, String token, String requestType) {
    return "{\"linkKind\":\""
        + kind
        + "\",\"token\":\""
        + token
        + "\",\"requestType\":\""
        + requestType
        + "\",\"requesterRole\":\"SELF\",\"contactChannel\":\"EMAIL\","
        + "\"contact\":\"rights@example.test\",\"requestNote\":\"요청합니다\","
        + "\"acknowledgedNoticeVersion\":\""
        + NOTICE_VERSION
        + "\"}";
  }

  private ResultActions send(String body) throws Exception {
    return mockMvc.perform(AuthFlowSupport.jsonPost(URL, body));
  }

  private ResultActions lookup(String receiptCode) throws Exception {
    return mockMvc.perform(
        AuthFlowSupport.jsonPost(URL + "/status", "{\"receiptCode\":\"" + receiptCode + "\"}"));
  }

  private String receiptOf(ResultActions result) throws Exception {
    return AuthFlowSupport.json(result.andExpect(status().isCreated()).andReturn())
        .get("receiptCode")
        .asString();
  }

  @Test
  void 접수하면_확인_코드를_한_번_돌려주고_해시만_저장한다() throws Exception {
    Links links = links();

    var result = send(body("CUSTOMER", links.customerToken(), "ACCESS")).andReturn();
    assertThat(result.getResponse().getStatus()).isEqualTo(201);
    JsonNode json = AuthFlowSupport.json(result);
    Set<String> keys = new HashSet<>();
    json.propertyNames().forEach(keys::add);
    assertThat(keys)
        .containsExactlyInAnyOrder(
            "receivedAt",
            "resultDueAt",
            "contactChannel",
            "maskedContact",
            "receiptCode",
            "receiptExpiresAt");
    String code = json.get("receiptCode").asString();
    assertThat(OffsetDateTime.parse(json.get("receiptExpiresAt").asString()))
        .isEqualTo(OffsetDateTime.parse(json.get("receivedAt").asString()).plusDays(30));

    String stored =
        jdbcTemplate.queryForObject(
            "SELECT receipt_hash FROM legal_guest_privacy_intake", String.class);
    assertThat(stored).isEqualTo(HmacSupport.sha256Hex(code)).isNotEqualTo(code);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_guest_privacy_intake WHERE contact_encrypted LIKE ?"
                    + " OR request_note LIKE ?",
                Integer.class,
                "%" + code + "%",
                "%" + code + "%"))
        .isZero();
  }

  @Test
  void 확인_코드로_본인_접수_한_건의_상태만_로그인_없이_조회한다() throws Exception {
    Links first = links();
    Links second = links();
    String firstCode = receiptOf(send(body("CUSTOMER", first.customerToken(), "DELETION")));
    String secondCode = receiptOf(send(body("CUSTOMER", second.customerToken(), "ACCESS")));

    lookup(firstCode)
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.requestType").value("DELETION"))
        .andExpect(jsonPath("$.status").value("RECEIVED"))
        .andExpect(jsonPath("$.verificationStatus").value("PENDING"))
        .andExpect(jsonPath("$.officeName").value(first.owner().office().getName()))
        .andExpect(jsonPath("$.closedAt").doesNotExist());
    lookup(secondCode)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestType").value("ACCESS"))
        .andExpect(jsonPath("$.officeName").value(second.owner().office().getName()));

    jdbcTemplate.update(
        "UPDATE legal_guest_privacy_intake SET status = 'CLOSED', closed_at = now(),"
            + " closed_reason = 'NOT_SUBJECT' WHERE receipt_hash = ?",
        HmacSupport.sha256Hex(firstCode));
    lookup(firstCode)
        .andExpect(jsonPath("$.status").value("CLOSED"))
        .andExpect(jsonPath("$.closedAt").exists());
  }

  @Test
  void 모르는_코드와_형식이_틀린_본문은_거절하고_조회는_접수를_바꾸지_않는다() throws Exception {
    Links links = links();
    String code = receiptOf(send(body("CUSTOMER", links.customerToken(), "ACCESS")));

    assertError(lookup("not-a-real-code"), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(lookup(code + "x"), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(
            AuthFlowSupport.jsonPost(
                URL + "/status", "{\"receiptCode\":\"" + code + "\",\"officeId\":1}"))
        .andExpect(status().isBadRequest());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_guest_privacy_intake WHERE status = 'RECEIVED'",
                Integer.class))
        .isEqualTo(1);
  }

  @Test
  void 유효기간이_지난_코드는_접수_기록을_유지한_채_조회할_수_없다() throws Exception {
    Links links = links();
    String code = receiptOf(send(body("CUSTOMER", links.customerToken(), "ACCESS")));
    String hash = HmacSupport.sha256Hex(code);
    jdbcTemplate.update(
        "UPDATE legal_guest_privacy_intake SET received_at = now() - interval '29 days'"
            + " WHERE receipt_hash = ?",
        hash);
    lookup(code).andExpect(status().isOk());

    jdbcTemplate.update(
        "UPDATE legal_guest_privacy_intake SET received_at = now() - interval '31 days'"
            + " WHERE receipt_hash = ?",
        hash);
    assertError(lookup(code), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM legal_guest_privacy_intake WHERE receipt_hash = ?",
                String.class,
                hash))
        .isEqualTo("RECEIVED");
  }

  @Test
  void 같은_사무소의_정식_요청만_접수_상태에_반영한다() throws Exception {
    Links links = links();
    var otherOffice = newStaff(OfficeMembershipRole.OWNER).office().getId();
    String code = receiptOf(send(body("CUSTOMER", links.customerToken(), "ACCESS")));
    String hash = HmacSupport.sha256Hex(code);
    Long requestId =
        jdbcTemplate.queryForObject(
            """
        INSERT INTO privacy_request
            (office_id, request_type, identity_status, legal_basis, legal_due_at, internal_due_at,
             request_scope, status, handler_type)
        VALUES (?, 'ACCESS', 'VERIFIED', 'test basis', now(), now(),
                'internal test scope', 'REVIEWING', 'OFFICE')
        RETURNING id
        """,
            Long.class,
            links.owner().office().getId());
    jdbcTemplate.update(
        "UPDATE legal_guest_privacy_intake SET status = 'CONVERTED',"
            + " verification_status = 'VERIFIED', privacy_request_id = ? WHERE receipt_hash = ?",
        requestId,
        hash);
    lookup(code)
        .andExpect(jsonPath("$.status").value("CONVERTED"))
        .andExpect(jsonPath("$.closedAt").doesNotExist());
    jdbcTemplate.update(
        "UPDATE privacy_request SET office_id = ?, status = 'COMPLETED', completed_at = now()"
            + " WHERE id = ?",
        otherOffice,
        requestId);
    lookup(code)
        .andExpect(jsonPath("$.status").value("CONVERTED"))
        .andExpect(jsonPath("$.closedAt").doesNotExist());

    jdbcTemplate.update(
        "UPDATE privacy_request SET office_id = ? WHERE id = ?",
        links.owner().office().getId(),
        requestId);
    lookup(code)
        .andExpect(jsonPath("$.status").value("CLOSED"))
        .andExpect(jsonPath("$.closedAt").exists())
        .andExpect(jsonPath("$.requestScope").doesNotExist());

    jdbcTemplate.update(
        "UPDATE privacy_request SET status = 'REJECTED', completed_at = NULL WHERE id = ?",
        requestId);
    jdbcTemplate.update(
        """
        INSERT INTO privacy_request_event
            (privacy_request_id, event_type, new_status, action_detail)
        VALUES (?, 'REJECT', 'REJECTED', 'internal test decision')
        """,
        requestId);
    lookup(code)
        .andExpect(jsonPath("$.status").value("CLOSED"))
        .andExpect(jsonPath("$.closedAt").exists())
        .andExpect(jsonPath("$.actionDetail").doesNotExist());
  }

  @ParameterizedTest
  @CsvSource({"0,7", "1,8", "3,10", "4,10"})
  void 최초_접수와_정식_요청_전환으로_공개와_운영_결과_기한을_정한다(int conversionDay, int dueDay) throws Exception {
    Links links = links();
    String code = receiptOf(send(body("CUSTOMER", links.customerToken(), "ACCESS")));
    String hash = HmacSupport.sha256Hex(code);
    Instant received = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(6, ChronoUnit.DAYS);
    Instant intakeCap = received.plus(10, ChronoUnit.DAYS);
    jdbcTemplate.update(
        "UPDATE legal_guest_privacy_intake SET received_at = ?, internal_due_at = ?"
            + " WHERE receipt_hash = ?",
        Timestamp.from(received),
        Timestamp.from(received.plus(3, ChronoUnit.DAYS)),
        hash);
    assertThat(resultDueAt(code)).isEqualTo(intakeCap);

    long requestId =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO privacy_request
                (office_id, request_type, identity_status, received_at, legal_basis, legal_due_at,
                 internal_due_at, request_scope, status, handler_type)
            VALUES (?, 'ACCESS', 'VERIFIED', ?, 'test basis', ?, ?, 'test scope',
                    'FORWARDED', 'OFFICE') RETURNING id
            """,
            Long.class,
            links.owner().office().getId(),
            Timestamp.from(received),
            Timestamp.from(intakeCap),
            Timestamp.from(intakeCap));
    long operatorId =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO operator_account
              (kakao_provider_key, name, status, mfa_enabled, totp_secret_encrypted)
            VALUES ('guest-conversion-test', '담당자', 'ACTIVE', true, 'unused-fixture') RETURNING id
            """,
            Long.class);
    jdbcTemplate.update(
        """
        INSERT INTO privacy_request_event
          (privacy_request_id, event_type, previous_status, new_status, action_detail,
           actor_operator_id, occurred_at)
        VALUES (?, 'RECEIVED', NULL, 'RECEIVED', 'test conversion', ?, ?),
               (?, 'FORWARD', 'RECEIVED', 'FORWARDED', 'test handover', ?, ?)
        """,
        requestId,
        operatorId,
        Timestamp.from(received.plus(conversionDay, ChronoUnit.DAYS)),
        requestId,
        operatorId,
        Timestamp.from(received.plus(conversionDay + 1L, ChronoUnit.DAYS)));

    // An event alone does not change the deadline before the verified intake is linked.
    assertThat(resultDueAt(code)).isEqualTo(intakeCap);
    jdbcTemplate.update(
        "UPDATE legal_guest_privacy_intake SET status = 'CONVERTED',"
            + " verification_status = 'VERIFIED', privacy_request_id = ? WHERE receipt_hash = ?",
        requestId,
        hash);
    Instant expected = received.plus(dueDay, ChronoUnit.DAYS);
    assertThat(resultDueAt(code)).isEqualTo(expected);
    var ops = opsPrivacyRequests.request(requestId).orElseThrow();
    assertThat(ops.legalDueAt()).isEqualTo(expected);
    assertThat(ops.internalDueAt()).isEqualTo(expected);
  }

  private Instant resultDueAt(String receiptCode) throws Exception {
    var response = AuthFlowSupport.json(lookup(receiptCode).andExpect(status().isOk()).andReturn());
    return OffsetDateTime.parse(response.get("resultDueAt").asString()).toInstant();
  }

  @Test
  void 기한에_따라_같은_사무소_대표에게_안내하고_요청자_상태에_게시한다() throws Exception {
    Links links = links();
    Links unrelated = links();
    String receipt = receiptOf(send(body("CUSTOMER", links.customerToken(), "ACCESS")));
    String hash = HmacSupport.sha256Hex(receipt);
    long office = links.owner().office().getId();
    Long request =
        jdbcTemplate.queryForObject(
            """
        INSERT INTO privacy_request
            (office_id, request_type, identity_status, received_at, legal_basis, legal_due_at,
             internal_due_at, request_scope, status, handler_type)
        VALUES (?, 'ACCESS', 'VERIFIED', now() - interval '11 days', 'test basis',
                now() - interval '1 day', now() - interval '1 day',
                'private test scope', 'FORWARDED', 'OFFICE') RETURNING id
        """,
            Long.class,
            office);
    jdbcTemplate.update(
        """
        UPDATE legal_guest_privacy_intake SET status = 'CONVERTED', verification_status = 'VERIFIED',
            privacy_request_id = ?, received_at = now() - interval '11 days'
        WHERE receipt_hash = ?
        """,
        request,
        hash);
    jdbcTemplate.update(
        """
        INSERT INTO privacy_request_event
              (privacy_request_id, event_type, new_status, action_detail, occurred_at)
        VALUES (?, 'FORWARD', 'FORWARDED', 'private test forwarding', now() - interval '8 days')
        """,
        request);
    Instant now = Instant.now();
    assertThat(followup.runDue(now)).isEqualTo(5);
    assertThat(followup.runDue(now.plusSeconds(60))).isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM guest_privacy_followup f
                JOIN legal_guest_privacy_intake i ON i.id = f.intake_id
                JOIN privacy_request_event e
                  ON e.privacy_request_id = f.privacy_request_id AND e.event_type = 'FORWARD'
                WHERE f.privacy_request_id = ?
                  AND ((f.action IN ('LATE_OWNER','LATE_REQUESTER')
                        AND f.scheduled_at = e.occurred_at + interval '120 hours')
                    OR (f.action = 'FINAL_OWNER'
                        AND f.scheduled_at = i.received_at + interval '192 hours')
                    OR (f.action = 'DUE_REQUESTER'
                        AND f.scheduled_at = i.received_at + interval '240 hours'))
                """,
                Integer.class,
                request))
        .isEqualTo(4);

    var notices =
        jdbcTemplate.queryForList(
            "SELECT recipient_user_id, office_id, message FROM notification"
                + " WHERE notification_type = 'PRIVACY_REQUEST'");
    assertThat(notices)
        .hasSize(3)
        .allSatisfy(
            row -> {
              assertThat(row.get("recipient_user_id")).isEqualTo(links.owner().user().getId());
              assertThat(row.get("office_id"))
                  .isEqualTo(office)
                  .isNotEqualTo(unrelated.owner().office().getId());
              assertThat(row.get("message").toString())
                  .contains("열람")
                  .doesNotContain("private", "@");
            });
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_delivery d JOIN notification n ON"
                    + " n.id=d.notification_id WHERE n.notification_type='PRIVACY_REQUEST'",
                Integer.class))
        .isZero();
    lookup(receipt)
        .andExpect(jsonPath("$.followupCode").value("DUE_REQUESTER"))
        .andExpect(jsonPath("$.requestScope").doesNotExist());

    var privacy = noticeOperator(OperatorRole.PRIVACY);
    var billing = noticeOperator(OperatorRole.BILLING);
    String noticesPath = "/api/ops/privacy-requests/" + request + "/requester-notices";
    var response =
        mockMvc
            .perform(authedGet(noticesPath, privacy.cookie()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].action").value("LATE_REQUESTER"))
            .andExpect(jsonPath("$[1].action").value("DUE_REQUESTER"))
            .andReturn();
    assertThat(AuthFlowSupport.json(response).toString())
        .doesNotContain("rights@example.test", receipt);
    assertError(mockMvc.perform(authedGet(noticesPath, billing.cookie())), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(authedGet(noticesPath, cookieOf(links.owner()))),
        ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(authedGet(noticesPath, null)), ErrorCode.UNAUTHENTICATED);

    long operator = privacy.id();
    var pending = followup.requesterNotices(request);
    assertThat(pending).hasSize(2).allSatisfy(notice -> assertThat(notice.notifiedAt()).isNull());
    var queue = followup.pendingRequesterNotices(com.sairo.be.global.support.PageQuery.of(0, 25));
    assertThat(queue.totalElements()).isEqualTo(2);
    assertThat(queue.items())
        .hasSize(2)
        .allSatisfy(
            item -> {
              assertThat(item.requestId()).isEqualTo(request);
              assertThat(item.verifiedChannel()).isEqualTo("EMAIL");
            });
    deadlineScan.monitorRequesterNotices(now);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT status, error_code FROM system_job_run WHERE job_name=?",
                GuestIntakeDeadlineScanService.REQUESTER_NOTICE_JOB))
        .containsEntry("status", "FAILED")
        .containsEntry("error_code", GuestIntakeDeadlineScanService.REQUESTER_NOTICE_PENDING);
    assertThatThrownBy(
            () ->
                followup.confirmRequesterNotice(
                    operator,
                    request,
                    "DUE_REQUESTER",
                    "EMAIL",
                    now,
                    false,
                    null,
                    null,
                    null,
                    null))
        .isInstanceOf(BusinessException.class);
    var confirmed =
        followup.confirmRequesterNotice(
            operator, request, "DUE_REQUESTER", "EMAIL", now, true, null, null, null, null);
    assertThat(confirmed.channel()).isEqualTo("EMAIL");
    mockMvc
        .perform(authedGet(noticesPath, privacy.cookie()))
        .andExpect(jsonPath("$[1].channel").value("EMAIL"))
        .andExpect(jsonPath("$[1].notifiedAt").exists());
    assertThat(followup.pendingRequesterNoticeCount(now)).isEqualTo(1);
    assertThat(
            followup.confirmRequesterNotice(
                operator, request, "DUE_REQUESTER", "EMAIL", now, true, null, null, null, null))
        .isEqualTo(confirmed);
    assertThatThrownBy(
            () ->
                followup.confirmRequesterNotice(
                    operator, request, "DUE_REQUESTER", "PHONE", now, true, null, null, null, null))
        .isInstanceOf(BusinessException.class);
    Instant completedAt = now.minusSeconds(1);
    jdbcTemplate.update(
        "UPDATE privacy_request SET status = 'COMPLETED', completed_at = ? WHERE id = ?",
        java.sql.Timestamp.from(completedAt),
        request);
    assertThat(followup.pendingRequesterNoticeCount(now)).isZero();
    assertThatThrownBy(
            () ->
                followup.confirmRequesterNotice(
                    operator,
                    request,
                    "LATE_REQUESTER",
                    "EMAIL",
                    now,
                    true,
                    null,
                    null,
                    null,
                    null))
        .isInstanceOf(BusinessException.class);
    var historical =
        followup.confirmRequesterNotice(
            operator,
            request,
            "LATE_REQUESTER",
            "EMAIL",
            completedAt.minusSeconds(1),
            true,
            null,
            null,
            null,
            null);
    assertThat(historical.notifiedAt()).isBefore(completedAt);
    deadlineScan.monitorRequesterNotices(now);
    assertThat(followup.pendingRequesterNoticeCount(now)).isZero();
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT status, error_code FROM system_job_run WHERE job_name=?",
                GuestIntakeDeadlineScanService.REQUESTER_NOTICE_JOB))
        .containsEntry("status", "SUCCESS")
        .containsEntry("error_code", null);
  }

  private record ResultNoticeFixture(long operator, long request, Instant received, Instant due) {}

  private ResultNoticeFixture resultNoticeFixture(String requestType, Instant received)
      throws Exception {
    Links links = links();
    String receipt = receiptOf(send(body("CUSTOMER", links.customerToken(), requestType)));
    long office = links.owner().office().getId();
    Instant converted = received.plus(2, ChronoUnit.HOURS);
    Instant due = converted.plus(7, ChronoUnit.DAYS);
    long operator = noticeOperator(OperatorRole.PRIVACY).id();
    long request =
        jdbcTemplate.queryForObject(
            """
        INSERT INTO privacy_request
            (office_id, request_type, identity_status, received_at, legal_basis, legal_due_at,
             internal_due_at, request_scope, status, handler_type)
        VALUES (?, ?, 'VERIFIED', ?, 'test basis', ?, ?, 'private scope', 'FORWARDED', 'OFFICE')
        RETURNING id
        """,
            Long.class,
            office,
            requestType,
            Timestamp.from(received),
            Timestamp.from(due),
            Timestamp.from(due));
    jdbcTemplate.update(
        """
        UPDATE legal_guest_privacy_intake SET status = 'CONVERTED', verification_status = 'VERIFIED',
            privacy_request_id = ?, received_at = ? WHERE receipt_hash = ?
        """,
        request,
        Timestamp.from(received),
        HmacSupport.sha256Hex(receipt));
    jdbcTemplate.update(
        """
        INSERT INTO privacy_request_event
          (privacy_request_id, actor_operator_id, event_type, new_status, action_detail, occurred_at)
        VALUES (?, ?, 'RECEIVED', 'RECEIVED', 'conversion', ?),
               (?, ?, 'FORWARD', 'FORWARDED', 'forward', ?)
        """,
        request,
        operator,
        Timestamp.from(converted),
        request,
        operator,
        Timestamp.from(received.plus(3, ChronoUnit.DAYS)));
    return new ResultNoticeFixture(operator, request, received, due);
  }

  @Test
  void earlierResultDeadlineQueuesVerifiedContactWithoutMovingOfficeReminders() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    var fixture = resultNoticeFixture("ACCESS", now.minus(7, ChronoUnit.DAYS));
    long operator = fixture.operator();
    long request = fixture.request();
    Instant received = fixture.received();
    Instant due = fixture.due();
    Instant extended = received.plus(12, ChronoUnit.DAYS);
    var evidence = new PostponementEvidence("PIPC_ACCESS_POSTPONEMENT", true, UUID.randomUUID());
    assertThat(followup.runDue(now)).isEqualTo(2);
    assertThat(followup.runDue(now)).isZero();
    var queue = followup.pendingRequesterNotices(com.sairo.be.global.support.PageQuery.of(0, 25));
    assertThat(queue.items())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.action()).isEqualTo("RESULT_DUE_REQUESTER");
              assertThat(item.scheduledAt()).isEqualTo(due.minus(1, ChronoUnit.DAYS));
              assertThat(item.resultDueAt()).isEqualTo(due);
              assertThat(item.verifiedChannel()).isEqualTo("EMAIL");
            });
    assertThat(followup.requesterNotices(request))
        .singleElement()
        .satisfies(item -> assertThat(item.extensionEligible()).isTrue());
    var progress =
        followup.confirmRequesterNotice(
            operator,
            request,
            "RESULT_DUE_REQUESTER",
            "EMAIL",
            now,
            true,
            "PROGRESS",
            "RECORD_COLLECTION",
            null,
            null);
    assertThat(progress.noticeKind()).isEqualTo("PROGRESS");
    assertThat(followup.pendingRequesterNoticeCount(now)).isEqualTo(1);
    assertThatThrownBy(
            () ->
                followup.confirmRequesterNotice(
                    operator,
                    request,
                    "RESULT_DUE_REQUESTER",
                    "EMAIL",
                    now,
                    true,
                    "EXTENSION",
                    "DOCUMENTED_JUSTIFIABLE_GROUND",
                    extended,
                    null))
        .isInstanceOf(BusinessException.class);
    var confirmed =
        followup.confirmRequesterNotice(
            operator,
            request,
            "RESULT_DUE_REQUESTER",
            "EMAIL",
            now,
            true,
            "EXTENSION",
            "DOCUMENTED_JUSTIFIABLE_GROUND",
            extended,
            evidence);
    assertThat(confirmed.notifiedAt()).isBeforeOrEqualTo(due);
    assertThat(confirmed.resultDueAt()).isEqualTo(due);
    assertThat(confirmed.noticeKind()).isEqualTo("ACCESS_POSTPONED_ON_TIME");
    assertThat(confirmed.extensionEligible()).isFalse();
    assertThat(confirmed.evidenceReference()).isEqualTo(evidence.evidenceReference());
    assertThat(confirmed.extendedDueAt()).isEqualTo(extended);
    assertThat(
            followup.confirmRequesterNotice(
                operator,
                request,
                "RESULT_DUE_REQUESTER",
                "EMAIL",
                now,
                true,
                "EXTENSION",
                "DOCUMENTED_JUSTIFIABLE_GROUND",
                extended,
                evidence))
        .isEqualTo(confirmed);
    assertThat(followup.pendingRequesterNoticeCount(now)).isZero();
    assertThat(followup.runDue(received.plus(10, ChronoUnit.DAYS))).isEqualTo(4);
    assertThat(followup.pendingRequesterNoticeCount(received.plus(10, ChronoUnit.DAYS)))
        .isEqualTo(2);
    assertThat(followup.pendingRequesterNoticeCount(extended)).isEqualTo(3);
    assertThat(
            jdbcTemplate
                .queryForObject(
                    "SELECT scheduled_at FROM guest_privacy_followup WHERE privacy_request_id = ?"
                        + " AND action = 'FINAL_OWNER'",
                    Timestamp.class,
                    request)
                .toInstant())
        .isEqualTo(received.plus(8, ChronoUnit.DAYS));
  }

  @ParameterizedTest
  @CsvSource({
    "ACCESS,true",
    "ACCESS,false",
    "CORRECTION,false",
    "DELETION,false",
    "SUSPENSION,false"
  })
  void lateAndIneligibleNoticesNeverMoveTheDeadline(String requestType, boolean wasSentOnTime)
      throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    var fixture = resultNoticeFixture(requestType, now.minus(8, ChronoUnit.DAYS));
    Instant due = fixture.due();
    Instant reported = wasSentOnTime ? due.minusSeconds(60) : now;
    Instant extended = now.plus(4, ChronoUnit.DAYS);
    var evidence = new PostponementEvidence("PIPC_ACCESS_POSTPONEMENT", true, UUID.randomUUID());
    followup.runDue(now);
    assertThat(followup.requesterNotices(fixture.request()))
        .anySatisfy(
            item -> {
              assertThat(item.resultDueAt()).isEqualTo(due);
              assertThat(item.extensionEligible()).isFalse();
            });
    long pending = followup.pendingRequesterNoticeCount(now);
    assertThat(pending).isPositive();
    if ("ACCESS".equals(requestType)) {
      var late =
          followup.confirmRequesterNotice(
              fixture.operator(),
              fixture.request(),
              "RESULT_DUE_REQUESTER",
              "EMAIL",
              reported,
              true,
              "EXTENSION",
              "DOCUMENTED_JUSTIFIABLE_GROUND",
              extended,
              evidence);
      assertThat(late.noticeKind()).isEqualTo("ACCESS_POSTPONEMENT_LATE");
      assertThat(late.resultDueAt()).isEqualTo(due);
      assertThat(late.recordedAt()).isAfter(due);
    } else {
      assertThatThrownBy(
              () ->
                  followup.confirmRequesterNotice(
                      fixture.operator(),
                      fixture.request(),
                      "RESULT_DUE_REQUESTER",
                      "EMAIL",
                      reported,
                      true,
                      "EXTENSION",
                      "DOCUMENTED_JUSTIFIABLE_GROUND",
                      extended,
                      evidence))
          .isInstanceOf(BusinessException.class);
    }
    assertThat(followup.pendingRequesterNoticeCount(now)).isEqualTo(pending);
  }

  @Test
  void 만료되거나_폐기된_링크로도_권리_요청을_접수한다() throws Exception {
    Links links = links();
    jdbcTemplate.update(
        "UPDATE visit_customer_link SET expires_at = now() - interval '1 minute',"
            + " issued_at = now() - interval '2 minutes'");
    jdbcTemplate.update(
        "UPDATE visit_approver_property_link SET expires_at = now() - interval '1 minute',"
            + " issued_at = now() - interval '2 minutes'");

    String customer = receiptOf(send(body("CUSTOMER", links.customerToken(), "ACCESS")));
    String approver = receiptOf(send(body("APPROVER_PROPERTY", links.approverToken(), "ACCESS")));
    lookup(customer).andExpect(status().isOk());
    lookup(approver).andExpect(status().isOk());

    jdbcTemplate.update("UPDATE visit_customer_link SET revoked_at = now()");
    send(body("CUSTOMER", links.customerToken(), "DELETION")).andExpect(status().isCreated());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_guest_privacy_intake", Integer.class))
        .isEqualTo(3);
  }

  @Test
  void 알_수_없는_토큰은_만료와_상관없이_404이고_아무것도_남기지_않는다() throws Exception {
    links();

    assertError(
        send(body("CUSTOMER", "unknown-token-value", "ACCESS")), ErrorCode.PUBLIC_LINK_NOT_FOUND);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_guest_privacy_intake", Integer.class))
        .isZero();
  }

  @Test
  void 동의_철회_요청_종류를_받고_다른_사무소_접수와_섞이지_않는다() throws Exception {
    Links first = links();
    Links second = links();

    String code = receiptOf(send(body("CUSTOMER", first.customerToken(), "CONSENT_WITHDRAWAL")));
    send(body("CUSTOMER", second.customerToken(), "ACCESS")).andExpect(status().isCreated());

    lookup(code)
        .andExpect(jsonPath("$.requestType").value("CONSENT_WITHDRAWAL"))
        .andExpect(jsonPath("$.officeName").value(first.owner().office().getName()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT office_id FROM legal_guest_privacy_intake WHERE request_type ="
                    + " 'CONSENT_WITHDRAWAL'",
                Long.class))
        .isEqualTo(first.owner().office().getId());
  }
}
