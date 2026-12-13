package com.sairo.be.domain.home.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.billing.service.BillingNoticeDispatcher;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository;
import com.sairo.be.domain.home.service.NotificationDeliveryService;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.OfficeBuilder;
import com.sairo.be.support.fixture.TestData;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class NotificationEmailRecipientIntegrationTest extends AuthIntegrationTestBase {

  private static final String VERIFIED_EMAIL = "verified-owner@example.test";
  private static final String UNVERIFIED_EMAIL = "unverified-owner@example.test";
  private static final String REFERENCE_EMAIL = "kakao-reference@example.test";

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @Autowired private NotificationPublisher publisher;
  @Autowired private NotificationDeliveryService deliveryService;
  @Autowired private NotificationDeliveryRepository deliveryRepository;
  @Autowired private BillingNoticeDispatcher dispatcher;

  private TestData data;
  private Office office;

  @BeforeEach
  void setUpOffice() {
    data = new TestData(appUserRepository, officeRepository, officeMembershipRepository);
    office = officeRepository.saveAndFlush(OfficeBuilder.anOffice().build());
  }

  private AppUser verifiedOwner() {
    AppUser user =
        appUserRepository.saveAndFlush(
            AppUserBuilder.anAppUser().emailLogin(VERIFIED_EMAIL, PASSWORD).build());
    data.approvedStaffIn(office, user, OfficeMembershipRole.OWNER);
    return user;
  }

  private AppUser kakaoOnlyOwner() {
    AppUser user = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    jdbcTemplate.update(
        "UPDATE app_user SET kakao_reference_email = ? WHERE id = ?",
        REFERENCE_EMAIL,
        user.getId());
    data.approvedStaffIn(office, user, OfficeMembershipRole.OWNER);
    return user;
  }

  private void publishPaymentNotice() {
    publisher.publishToOwners(
        office.getId(),
        new Notice(
            office.getId(),
            null,
            "PAYMENT",
            "결제 안내 알림함 문구",
            "SUBSCRIPTION",
            null,
            "PAYMENT_SUCCEEDED_RENEWAL",
            "[사이로] 구독 갱신 결제가 완료되었습니다",
            "메일 본문"));
  }

  private Map<String, Object> delivery() {
    return jdbcTemplate.queryForMap(
        "SELECT d.status, d.last_error_code, d.attempt_count FROM notification_delivery d JOIN"
            + " notification n ON n.id = d.notification_id WHERE n.office_id = ? ORDER BY d.id"
            + " LIMIT 1",
        office.getId());
  }

  private long inboxRows(long userId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification WHERE recipient_user_id = ? AND notification_type ="
            + " 'PAYMENT' AND message = '결제 안내 알림함 문구'",
        Long.class,
        userId);
  }

  @Test
  void 인증된_로그인_이메일이_있는_대표에게만_메일을_보내고_전달_완료로_남긴다() {
    AppUser owner = verifiedOwner();
    publishPaymentNotice();

    assertThat(deliveryService.deliverDue()).isEqualTo(1);

    assertThat(mailSender.sent()).hasSize(1);
    assertThat(mailSender.sent().getFirst().to()).isEqualTo(VERIFIED_EMAIL);
    assertThat(delivery()).containsEntry("status", "DELIVERED");
    assertThat(inboxRows(owner.getId())).isEqualTo(1);
  }

  @Test
  void 카카오_참고_이메일만_있는_대표에게는_메일을_보내지_않고_알림함은_남기고_인증_안_됨_사유를_기록한다() {
    AppUser owner = kakaoOnlyOwner();
    publishPaymentNotice();

    deliveryService.deliverDue();

    assertThat(mailSender.sent()).isEmpty();
    assertThat(inboxRows(owner.getId())).isEqualTo(1);
    assertThat(delivery())
        .containsEntry("status", "FAILED")
        .containsEntry("last_error_code", "EMAIL_NOT_VERIFIED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM system_job_run", Long.class))
        .isZero();
  }

  @Test
  void 인증되지_않은_로그인_이메일은_수신자로_쓰지_않는다() {
    AppUser owner = verifiedOwner();
    jdbcTemplate.update(
        "UPDATE app_user SET email = ?, email_verified_at = NULL WHERE id = ?",
        UNVERIFIED_EMAIL,
        owner.getId());
    publishPaymentNotice();

    deliveryService.deliverDue();

    assertThat(mailSender.sent()).isEmpty();
    assertThat(inboxRows(owner.getId())).isEqualTo(1);
    assertThat(delivery()).containsEntry("last_error_code", "EMAIL_NOT_VERIFIED");
  }

  @Test
  void 이메일이_전혀_없는_계정에는_수신자_없음_사유를_기록한다() {
    AppUser owner = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    data.approvedStaffIn(office, owner, OfficeMembershipRole.OWNER);
    publishPaymentNotice();

    deliveryService.deliverDue();

    assertThat(mailSender.sent()).isEmpty();
    assertThat(delivery()).containsEntry("last_error_code", "NO_RECIPIENT_EMAIL");
  }

  @Test
  void 알림을_만든_뒤_대표가_바뀌면_이전_대표에게는_결제_메일을_보내지_않는다() {
    AppUser owner = verifiedOwner();
    publishPaymentNotice();
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'AGENT' WHERE office_id = ? AND user_id = ?",
        office.getId(),
        owner.getId());

    deliveryService.deliverDue();

    assertThat(mailSender.sent()).isEmpty();
    assertThat(inboxRows(owner.getId())).isEqualTo(1);
    assertThat(delivery())
        .containsEntry("status", "FAILED")
        .containsEntry("last_error_code", "RECIPIENT_NOT_AUTHORIZED");
  }

  @Test
  void 알림을_만든_뒤_탈퇴한_계정에는_보내지_않는다() {
    AppUser owner = verifiedOwner();
    publishPaymentNotice();
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        owner.getId());

    deliveryService.deliverDue();

    assertThat(mailSender.sent()).isEmpty();
    assertThat(delivery()).containsEntry("last_error_code", "NO_RECIPIENT_EMAIL");
  }

  @Test
  void 시도_표식이_남은_채_끝나지_않은_행은_다시_보내지_않고_확인_불가로_운영_기록을_남긴다() {
    verifiedOwner();
    publishPaymentNotice();
    jdbcTemplate.update(
        "UPDATE notification_delivery SET last_error_code = 'SEND_IN_PROGRESS', attempt_count = 1");

    deliveryService.deliverDue();

    assertThat(mailSender.sent()).isEmpty();
    assertThat(delivery())
        .containsEntry("status", "ABANDONED")
        .containsEntry("last_error_code", "OUTCOME_UNKNOWN");
    List<String> codes =
        jdbcTemplate.queryForList(
            "SELECT error_code FROM system_job_run WHERE job_name ="
                + " 'notification-delivery-retry'",
            String.class);
    assertThat(codes).containsExactly("DELIVERY_OUTCOME_UNKNOWN");
  }

  @Test
  void 보낸_뒤_정상_완료한_행은_시도_표식을_남기지_않는다() {
    verifiedOwner();
    publishPaymentNotice();

    deliveryService.deliverDue();

    assertThat(delivery()).containsEntry("last_error_code", null);
  }

  @Test
  void 이전_임대_작업자는_새_임대로_넘어간_발송_결과를_덮어쓸_수_없다() {
    verifiedOwner();
    publishPaymentNotice();
    Instant first = Instant.now().plusSeconds(1);
    Instant next = first.plus(NotificationDeliveryRepository.CLAIM_LEASE).plusSeconds(1);
    long id = deliveryRepository.claimDue(first, 1).getFirst().id();
    assertThat(
            deliveryRepository.markSending(
                id, first.plus(NotificationDeliveryRepository.CLAIM_LEASE), first))
        .isTrue();
    assertThat(deliveryRepository.claimDue(next, 1).getFirst().id()).isEqualTo(id);

    deliveryRepository.markDelivered(id, 1, first);
    deliveryRepository.markRetry(id, 1, first, first.plusSeconds(15), "OLD");
    assertThat(deliveryRepository.markTerminal(id, "FAILED", 1, first, "OLD")).isFalse();
    assertThat(delivery())
        .containsEntry("status", "PENDING")
        .containsEntry("last_error_code", "SEND_IN_PROGRESS");

    assertThat(deliveryRepository.markTerminal(id, "ABANDONED", 1, next, "OUTCOME_UNKNOWN"))
        .isTrue();
    assertThat(delivery())
        .containsEntry("status", "ABANDONED")
        .containsEntry("last_error_code", "OUTCOME_UNKNOWN");
  }

  @Test
  void 인증된_이메일이_없어도_동의_요청과_갱신_예정과_해지와_환불_안내는_알림함에_같은_문구로_남는다() {
    AppUser owner = kakaoOnlyOwner();
    Instant at = Instant.parse("2027-04-20T01:00:00Z");

    dispatcher.launchRenewalConsent(office.getId(), at, 12_345L, "1234");
    dispatcher.paymentUpcoming(office.getId(), at, 12_345L, 3, null, null);
    dispatcher.cancellationScheduled(office.getId(), at);
    dispatcher.refundApproved(office.getId(), 12_345L, "계산 근거 문구");

    List<String> messages =
        jdbcTemplate.queryForList(
            "SELECT message FROM notification WHERE recipient_user_id = ? ORDER BY id",
            String.class,
            owner.getId());
    assertThat(messages).hasSize(4);
    assertThat(messages.get(0))
        .contains("2027-04-20 10:00에 무료(월 0원) 이용이 끝납니다.")
        .contains("정상 월 요금 12,345원(VAT 포함)")
        .contains("등록된 카드(끝 4자리 1234)")
        .contains("철회·해지 시 구독이 종료되고 청구되지 않습니다.");
    assertThat(messages.get(1)).isEqualTo("2027-04-20 10:00에 12,345원이 결제됩니다");
    assertThat(messages.get(2)).contains("2027-04-20 10:00에 종료됩니다").contains("다음 결제부터 청구되지 않습니다");
    assertThat(messages.get(3))
        .contains("환불 금액 12,345원")
        .contains("아직 카드 승인 취소가 끝난 것은 아닙니다")
        .contains("계산 근거 문구");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_delivery WHERE channel = 'EMAIL'", Long.class))
        .isEqualTo(4L);

    deliveryService.deliverDue();

    assertThat(mailSender.sent()).isEmpty();
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notification", Long.class))
        .isEqualTo(4L);
  }
}
