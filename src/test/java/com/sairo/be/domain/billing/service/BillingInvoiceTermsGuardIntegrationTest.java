package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class BillingInvoiceTermsGuardIntegrationTest extends AuthIntegrationTestBase {

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;

  private BillingFixtures fixtures;
  private TestData.Staff owner;
  private long invoiceId;

  @BeforeEach
  void seed() {
    fixtures = new BillingFixtures(jdbcTemplate);
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    Instant now = Instant.now();
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("ACTIVE")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
    long consentId =
        fixtures.consent(
            subscriptionId, owner.user().getId(), owner.office().getId(), 39_900, 3_627, 39_900);
    invoiceId =
        fixtures
            .invoice(owner.office().getId(), subscriptionId, consentId)
            .status("UNBILLED")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
  }

  private void assertRejected(String assignment) {
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_invoice SET " + assignment + " WHERE id = ?", invoiceId))
        .rootCause()
        .isInstanceOfSatisfying(
            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("55000"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "amount = amount + 1",
        "vat_included_amount = vat_included_amount + 1",
        "amount = amount - 100, vat_included_amount = vat_included_amount - 100",
        "consent_amount_limit = consent_amount_limit + 100000",
        "billing_period_start = billing_period_start - interval '1 day'",
        "billing_period_end = billing_period_end + interval '1 day'",
        "purchase_consent_id = NULL",
        "subscription_id = NULL",
        "invoice_kind = 'ONE_TIME'",
        "member_count_snapshot = member_count_snapshot + 1",
        "unit_price_snapshot = unit_price_snapshot + 1",
        "price_version = 'OTHER'",
        "consent_version = 'OTHER'",
        "consented_at = consented_at - interval '1 day'",
        "due_at = due_at + interval '1 day'",
        "supply_amount = supply_amount - 1, vat_amount = vat_amount + 1"
      })
  void 발행된_청구서의_청구_조건과_금액은_바꿀_수_없다(String assignment) {
    assertRejected(assignment);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT amount FROM billing_invoice WHERE id = ?", Long.class, invoiceId))
        .isEqualTo(39_900L);
  }

  @Test
  void 다른_사무소로_옮기는_UPDATE도_거부한다() {
    long otherOffice =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER)
            .office()
            .getId();
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_invoice SET office_id = ? WHERE id = ?",
                    otherOffice,
                    invoiceId))
        .rootCause()
        .isInstanceOf(SQLException.class);
  }

  @Test
  void 결제_상태와_재시도_결제_시각_환불_상태는_바꿀_수_있다() {
    jdbcTemplate.update(
        "UPDATE billing_invoice SET status = 'PROCESSING', next_retry_at = NULL WHERE id = ?",
        invoiceId);
    jdbcTemplate.update(
        "UPDATE billing_invoice SET status = 'FAILED', next_retry_at = now() WHERE id = ?",
        invoiceId);
    jdbcTemplate.update(
        "UPDATE billing_invoice SET status = 'PAID', paid_at = now(), next_retry_at = NULL"
            + " WHERE id = ?",
        invoiceId);
    jdbcTemplate.update(
        "UPDATE billing_invoice SET status = 'PARTIALLY_REFUNDED' WHERE id = ?", invoiceId);
    jdbcTemplate.update(
        "UPDATE billing_invoice SET status = 'FULLY_REFUNDED', amount = amount,"
            + " supply_amount = supply_amount WHERE id = ?",
        invoiceId);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId))
        .isEqualTo("FULLY_REFUNDED");
  }

  @Test
  void 공급가액과_부가세_분리는_비어_있을_때_한_번만_채울_수_있다() {
    long legacyId =
        jdbcTemplate.queryForObject(
            "INSERT INTO billing_invoice (office_id, invoice_kind, subscription_id,"
                + " billing_period_start, billing_period_end, amount, member_count_snapshot,"
                + " unit_price_snapshot, vat_included_amount, price_version, consent_version,"
                + " consent_amount_limit, consented_at, purchase_consent_id, status, due_at)"
                + " SELECT office_id, invoice_kind, subscription_id, billing_period_end,"
                + " billing_period_end + interval '30 days', amount, member_count_snapshot,"
                + " unit_price_snapshot, vat_included_amount, price_version, consent_version,"
                + " consent_amount_limit, consented_at, purchase_consent_id, 'UNBILLED',"
                + " billing_period_end FROM billing_invoice WHERE id = ? RETURNING id",
            Long.class,
            invoiceId);

    jdbcTemplate.update(
        "UPDATE billing_invoice SET supply_amount = 36273, vat_amount = 3627,"
            + " vat_rate_bp_snapshot = 1000 WHERE id = ?",
        legacyId);
    Map<String, Object> filled =
        jdbcTemplate.queryForMap(
            "SELECT supply_amount, vat_amount FROM billing_invoice WHERE id = ?", legacyId);
    assertThat(filled.get("supply_amount")).isEqualTo(36_273L);
    assertThat(filled.get("vat_amount")).isEqualTo(3_627L);

    invoiceId = legacyId;
    assertRejected("supply_amount = 36272, vat_amount = 3628");
    assertRejected("supply_amount = NULL, vat_amount = NULL, vat_rate_bp_snapshot = NULL");
  }
}
