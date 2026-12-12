package com.sairo.be.domain.legal.service;

import com.sairo.be.global.support.HmacSupport;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 재위탁 동의가 지금 요구하는 처리위탁 안내와 수탁사 목록 버전이다. 운영 콘솔로 게시된 시행 중 문서 가운데 재동의가 필요하다고 표시된 최신 버전을 쓴다. 두 문서 중
 * 하나라도 없으면 동의를 받을 수 없는 상태다.
 */
@Profile("!migrate")
@Component
public class SubprocessingConsentPolicy {

  public static final String NOTICE_DOC = "PROCESSING_OUTSOURCING";
  public static final String PROVIDER_LIST_DOC = "SUBPROCESSORS";
  public static final String RESTRICT_POLICY = "RESTRICT_NEW_CUSTOMER_DATA_WRITES";
  public static final String UNDECIDED_POLICY = "UNDECIDED";
  private static final Set<String> ALLOWED_POLICIES = Set.of(UNDECIDED_POLICY, RESTRICT_POLICY);

  public record DocumentVersion(String version, String body, String sha256, Instant effectiveAt) {}

  public record Requirement(DocumentVersion notice, DocumentVersion providerList) {

    public boolean matches(String noticeVersion, String providerListVersion) {
      return notice.version().equals(noticeVersion)
          && providerList.version().equals(providerListVersion);
    }
  }

  private final JdbcClient jdbcClient;
  private final Clock clock;
  private final boolean enabled;
  private final boolean customerEmailGate;
  private final LocalDate graceEndsOn;
  private final String postGracePolicy;
  private final boolean launchGuard;
  private final LocalDate effectiveOn;

  public SubprocessingConsentPolicy(
      JdbcClient jdbcClient,
      Clock clock,
      @Value("${sairo.privacy.subprocessing-consent.enabled:false}") boolean enabled,
      @Value("${sairo.privacy.subprocessing-consent.customer-email-gate:false}")
          boolean customerEmailGate,
      @Value("${sairo.privacy.subprocessing-consent.grace-ends-on:}") String graceEndsOn,
      @Value("${sairo.privacy.subprocessing-consent.post-grace-policy:UNDECIDED}")
          String postGracePolicy,
      @Value("${sairo.privacy.subprocessing-consent.launch-guard:false}") boolean launchGuard,
      @Value("${sairo.privacy.subprocessing-consent.effective-on:}") String effectiveOn) {
    this.jdbcClient = jdbcClient;
    this.clock = clock;
    this.enabled = enabled;
    this.customerEmailGate = customerEmailGate;
    this.postGracePolicy = postGracePolicy;
    this.launchGuard = launchGuard;
    if (enabled && !ALLOWED_POLICIES.contains(postGracePolicy)) {
      throw new IllegalStateException("재위탁 동의 post-grace-policy 값이 올바르지 않습니다.");
    }
    boolean restrict = enabled && RESTRICT_POLICY.equals(postGracePolicy);
    this.graceEndsOn = parseDate(graceEndsOn, "grace-ends-on", enabled, restrict);
    this.effectiveOn = parseDate(effectiveOn, "effective-on", enabled, restrict);
  }

  private static LocalDate parseDate(String value, String name, boolean enabled, boolean required) {
    if (value == null || value.isBlank()) {
      if (required) {
        throw new IllegalStateException("재위탁 동의 제한 정책에는 " + name + " 설정이 필요합니다.");
      }
      return null;
    }
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException e) {
      if (enabled) {
        throw new IllegalStateException("재위탁 동의 " + name + " 형식이 올바르지 않습니다.", e);
      }
      return null;
    }
  }

  public Optional<LocalDate> effectiveOn() {
    return Optional.ofNullable(effectiveOn);
  }

  public boolean restrictsCustomerDataWrites() {
    return enabled && RESTRICT_POLICY.equals(postGracePolicy);
  }

  public boolean launchGuard() {
    return launchGuard;
  }

  public Optional<LocalDate> graceEndsOn() {
    return Optional.ofNullable(graceEndsOn);
  }

  public String postGracePolicy() {
    return postGracePolicy;
  }

  public boolean enabled() {
    return enabled;
  }

  public boolean customerEmailGate() {
    return customerEmailGate;
  }

  public Optional<Requirement> current() {
    if (!enabled) {
      return Optional.empty();
    }
    Instant now = clock.instant();
    Optional<DocumentVersion> notice = latest(NOTICE_DOC, now);
    Optional<DocumentVersion> providers = latest(PROVIDER_LIST_DOC, now);
    if (notice.isEmpty() || providers.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new Requirement(notice.get(), providers.get()));
  }

  private Optional<DocumentVersion> latest(String docType, Instant now) {
    return jdbcClient
        .sql(
            "SELECT version, body, effective_at FROM policy_document WHERE doc_type = :type"
                + " AND status = 'PUBLISHED' AND requires_consent AND effective_at <= :now"
                + " ORDER BY effective_at DESC, id DESC LIMIT 1")
        .param("type", docType)
        .param("now", Timestamp.from(now))
        .query(
            (rs, i) ->
                new DocumentVersion(
                    rs.getString("version"),
                    rs.getString("body"),
                    HmacSupport.sha256Hex(rs.getString("body")),
                    rs.getTimestamp("effective_at").toInstant()))
        .optional();
  }
}
