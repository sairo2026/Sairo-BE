package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TimeRules;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.sql.Types;
import java.text.Normalizer;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("!migrate")
public class GeneralFlatRateEvidence {

  static final String CONTRACT = "FLAT_RATE_CONTRACT_V2";
  static final String CONVERSION = "FLAT_RATE_PAID_CONVERSION_V2";
  static final String RECONSENT = "FLAT_RATE_PAID_RECONSENT_V2";
  private static final Pattern FIELD = Pattern.compile("\\{([^}]+)}");
  private static final DateTimeFormatter DISPLAY_TIME =
      DateTimeFormatter.ofPattern("yyyy년 M월 d일 HH:mm (한국시간)", Locale.KOREA);
  private static final Properties COPY = loadCopy();

  private final JdbcClient jdbc;
  private final ObjectMapper mapper;

  public GeneralFlatRateEvidence(JdbcClient jdbc, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.mapper = mapper;
  }

  Statement contract(
      long officeId, String plan, int seats, long amount, long vat, String terms, Instant now) {
    Map<String, String> fields = baseFields(officeId, plan, seats, amount, vat, terms);
    Instant freeEnd =
        jdbc.sql("SELECT trial_ends_at FROM subscription WHERE office_id = :office")
            .param("office", officeId)
            .query(Timestamp.class)
            .optional()
            .map(Timestamp::toInstant)
            .orElse(null);
    String freeCopy =
        freeEnd == null
            ? render("FLAT_NO_TRIAL_V2", Map.of())
            : render(
                now.isBefore(freeEnd) ? "FLAT_FREE_ACTIVE_V2" : "FLAT_FREE_ENDED_V2",
                Map.of("무료 이용 종료일", display(freeEnd)));
    fields.put("현재 무료 이용 안내", freeCopy);
    return statement(CONTRACT, fields, "FLAT_CONTRACT_CONFIRM_V2", "FLAT_CONTRACT_REFUND_ACK_V2");
  }

  Statement payment(
      long officeId,
      String plan,
      int seats,
      long amount,
      long vat,
      String terms,
      boolean reconsent,
      Instant schedule,
      String lastFour) {
    Map<String, String> fields = baseFields(officeId, plan, seats, amount, vat, terms);
    String fullLastFour = BillingCustomer.fullLastFour(lastFour);
    fields.put("결제수단 표시", fullLastFour == null ? "등록한 카드" : "끝 네 자리 " + fullLastFour + " 카드");
    fields.put("갱신 일정", "첫 결제 성공 또는 확정된 현재 결제 주기를 기준으로 한 달마다");
    if (reconsent) {
      fields.put(
          "다음 결제 예정 시각",
          schedule == null ? "미납 건의 결제를 대표가 결제 화면에서 직접 재시도하는 시각" : display(schedule));
      return statement(
          RECONSENT, fields, "FLAT_RECONSENT_RECURRING_V2", "FLAT_RECONSENT_REFUND_ACK_V2");
    }
    fields.put("첫 결제 예정 시각", "대표가 결제를 직접 승인하는 시각");
    return statement(
        CONVERSION, fields, "FLAT_CONVERSION_RECURRING_V2", "FLAT_CONVERSION_REFUND_ACK_V2");
  }

  private Map<String, String> baseFields(
      long officeId, String plan, int seats, long amount, long vat, String terms) {
    String office =
        jdbc.sql("SELECT name FROM office WHERE id = :office")
            .param("office", officeId)
            .query(String.class)
            .single();
    return new LinkedHashMap<>(
        Map.of(
            "사무소명",
            office,
            "요금제명",
            plan,
            "정원",
            Integer.toString(seats),
            "월 이용료",
            String.format(Locale.KOREA, "%,d", amount),
            "부가가치세",
            String.format(Locale.KOREA, "%,d", vat),
            "약관 버전",
            terms,
            "해지 안내",
            "구독 화면에서 대표가 재인증하여 해지 예약을 하고 현재 이용 기간이 끝나면 종료하는 방법",
            "환불 안내",
            "구독·결제 약관 제13조와 환불정책에 따라 실제 결제액을 기준으로 결제한 수단에 환불하는 조건"));
  }

  private static String display(Instant instant) {
    return DISPLAY_TIME.format(TimeRules.toDisplayOffset(instant));
  }

  private static Statement statement(
      String version, Map<String, String> fields, String primaryCode, String refundCode) {
    String text = render(version, fields);
    return new Statement(
        version,
        text,
        FlatRateContractService.sha256(text),
        List.of(checkItem(primaryCode), checkItem(refundCode)));
  }

  private static CheckItem checkItem(String code) {
    String text = render(code, Map.of());
    return new CheckItem(code, text, FlatRateContractService.sha256(text));
  }

  private static String render(String code, Map<String, String> fields) {
    Matcher matcher = FIELD.matcher(COPY.getProperty(code));
    String rendered =
        matcher.replaceAll(
            match -> {
              String value = fields.get(match.group(1));
              if (value == null) {
                throw new IllegalArgumentException("Missing flat-rate statement field");
              }
              return Matcher.quoteReplacement(value);
            });
    return Normalizer.normalize(rendered.strip(), Normalizer.Form.NFC);
  }

  private static Properties loadCopy() {
    Properties copy = new Properties();
    try (var input =
        GeneralFlatRateEvidence.class.getResourceAsStream(
            "/billing/general-flat-rate-v2.properties")) {
      if (input == null) {
        throw new IllegalStateException("Flat-rate statement copy is missing");
      }
      copy.load(new InputStreamReader(input, StandardCharsets.UTF_8));
      return copy;
    } catch (IOException e) {
      throw new IllegalStateException("Could not load flat-rate statement copy", e);
    }
  }

  static void requireChecks(List<CheckItem> checks, List<Acknowledgement> acknowledged) {
    if (!checks.stream()
        .map(c -> new Acknowledgement(c.code(), c.sha256()))
        .toList()
        .equals(acknowledged)) {
      throw new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
  }

  String termsHash(String version) {
    return jdbc.sql(
            "SELECT content_hash FROM terms_catalog WHERE terms_code = :code AND terms_version = :version")
        .param("code", PurchaseConsentService.PURCHASE_TERMS_CODE)
        .param("version", version)
        .query(String.class)
        .optional()
        .map(String::strip)
        .orElseThrow(() -> new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH));
  }

  void record(
      StaffPrincipal owner,
      UUID contractId,
      UUID paidConsentId,
      long subscriptionId,
      String termsVersion,
      long amount,
      Instant now,
      Instant billingKeyRegisteredAt,
      Statement statement) {
    int inserted =
        jdbc.sql(
                """
            INSERT INTO billing_general_flat_rate_evidence
              (contract_id, paid_consent_id, subscription_id, office_id, membership_id, user_id,
               terms_version, terms_hash, amount_limit, statement_version, statement_text,
               statement_hash, check_items, acknowledged_at, billing_key_registered_at)
            SELECT :contract, CAST(:consent AS uuid), :subscription, :office, :membership, :user,
                   t.terms_version, t.content_hash, :amount, :version, :text, :hash,
                   CAST(:checks AS jsonb), :at, :keyRegisteredAt
              FROM terms_catalog t
             WHERE t.terms_code = :code AND t.terms_version = :terms
            """)
            .param("contract", contractId)
            .param("consent", paidConsentId, Types.OTHER)
            .param("subscription", subscriptionId)
            .param("office", owner.officeId())
            .param("membership", owner.membershipId())
            .param("user", owner.userId())
            .param("terms", termsVersion)
            .param("code", PurchaseConsentService.PURCHASE_TERMS_CODE)
            .param("amount", amount)
            .param("version", statement.version())
            .param("text", statement.text())
            .param("hash", statement.hash())
            .param("checks", mapper.writeValueAsString(statement.checkItems()))
            .param("at", Timestamp.from(now))
            .param(
                "keyRegisteredAt",
                billingKeyRegisteredAt == null
                    ? null
                    : TimeRules.toDisplayOffset(billingKeyRegisteredAt),
                Types.TIMESTAMP_WITH_TIMEZONE)
            .update();
    if (inserted != 1) {
      throw new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
  }

  Optional<Agreed> agreed(long purchaseConsentId) {
    return jdbc.sql(
            """
            SELECT e.terms_version, e.terms_hash, e.statement_version, e.statement_text,
                   e.statement_hash, e.check_items::text AS check_items
              FROM billing_general_flat_rate_evidence e
              JOIN billing_flat_rate_paid_consent pc ON pc.id = e.paid_consent_id
             WHERE pc.purchase_consent_id = :consent
            """)
        .param("consent", purchaseConsentId)
        .query(
            (rs, row) ->
                new Agreed(
                    rs.getString("terms_version"),
                    rs.getString("terms_hash").strip(),
                    new Statement(
                        rs.getString("statement_version"),
                        rs.getString("statement_text"),
                        rs.getString("statement_hash").strip(),
                        List.of(mapper.readValue(rs.getString("check_items"), CheckItem[].class)))))
        .optional();
  }

  record Agreed(String termsVersion, String termsHash, Statement statement) {}

  record Statement(String version, String text, String hash, List<CheckItem> checkItems) {}

  public record CheckItem(String code, String text, String sha256) {}

  public record Acknowledgement(String code, String sha256) {}
}
