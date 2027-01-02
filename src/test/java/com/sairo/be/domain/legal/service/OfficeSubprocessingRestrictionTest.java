package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository;
import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository.Event;
import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy.DocumentVersion;
import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy.Requirement;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class OfficeSubprocessingRestrictionTest {
  private static final long OFFICE = 1L;
  private static final Instant NOW = Instant.parse("2026-12-13T04:00:00Z");
  private static final SubprocessingPurpose REQUIRED = SubprocessingPurpose.SERVICE_INFRA;

  private final OfficeSubprocessingConsentRepository repository =
      mock(OfficeSubprocessingConsentRepository.class);
  private final SubprocessingConsentPolicy policy = mock(SubprocessingConsentPolicy.class);
  private final OfficeSubprocessingRestriction restriction =
      new OfficeSubprocessingRestriction(
          repository,
          policy,
          mock(OfficeMembershipLock.class),
          mock(AdvisoryLock.class),
          Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  void 운영에서는_정책이나_필수_문서가_없어도_신규_저장은_열리지_않는다() {
    when(policy.launchGuard()).thenReturn(true);
    assertThat(restriction.customerDataWriteBlocked(OFFICE)).isTrue();

    when(policy.restrictsCustomerDataWrites()).thenReturn(true);
    when(policy.current()).thenReturn(Optional.empty());
    assertThat(restriction.customerDataWriteBlocked(OFFICE)).isTrue();
  }

  @Test
  void 유예_중이어도_현재_서버의_두_문서와_체크_문구가_일치한_동의가_필요하다() {
    String noticeHash = "a".repeat(64);
    String providerHash = "b".repeat(64);
    String copyHash = SubprocessingConsentCopy.labelSha256(REQUIRED);
    when(policy.launchGuard()).thenReturn(true);
    when(policy.restrictsCustomerDataWrites()).thenReturn(true);
    when(policy.current())
        .thenReturn(
            Optional.of(
                new Requirement(
                    new DocumentVersion("1.1", "notice", noticeHash, NOW),
                    new DocumentVersion("1.1", "providers", providerHash, NOW))));
    when(policy.graceEndsOn()).thenReturn(Optional.of(LocalDate.of(2027, 1, 31)));
    when(repository.officeApprovedDate(OFFICE)).thenReturn(Optional.of(LocalDate.of(2026, 11, 1)));

    assertThat(restriction.customerDataWriteBlocked(OFFICE)).isTrue();
    when(repository.latest(OFFICE, REQUIRED.name()))
        .thenReturn(Optional.of(event("CONSENT", noticeHash, providerHash, copyHash)));
    assertThat(restriction.customerDataWriteBlocked(OFFICE)).isFalse();
    when(repository.latest(OFFICE, REQUIRED.name()))
        .thenReturn(Optional.of(event("CONSENT", noticeHash, "d".repeat(64), copyHash)));
    assertThat(restriction.customerDataWriteBlocked(OFFICE)).isTrue();
    when(repository.latest(OFFICE, REQUIRED.name()))
        .thenReturn(Optional.of(event("CONSENT", noticeHash, providerHash, "c".repeat(64))));
    assertThat(restriction.customerDataWriteBlocked(OFFICE)).isTrue();
    when(repository.latest(OFFICE, REQUIRED.name()))
        .thenReturn(Optional.of(event("WITHDRAWAL", noticeHash, providerHash, copyHash)));
    assertThat(restriction.customerDataWriteBlocked(OFFICE)).isTrue();
  }

  private static Event event(
      String action, String noticeHash, String providerHash, String copyHash) {
    return new Event(
        1L,
        OFFICE,
        REQUIRED.name(),
        "REQUIRED",
        action,
        "1.1",
        "1.1",
        noticeHash,
        providerHash,
        SubprocessingConsentCopy.VERSION,
        copyHash,
        2L,
        NOW);
  }
}
