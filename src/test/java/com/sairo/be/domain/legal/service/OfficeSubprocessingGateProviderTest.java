package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class OfficeSubprocessingGateProviderTest {

  private static SubprocessingConsentPolicy openPolicy() {
    SubprocessingConsentPolicy policy = mock(SubprocessingConsentPolicy.class);
    when(policy.launchGuard()).thenReturn(true);
    when(policy.enabled()).thenReturn(true);
    when(policy.customerEmailGate()).thenReturn(true);
    when(policy.current()).thenReturn(Optional.empty());
    return policy;
  }

  @Test
  void 메일_공급자가_resend이면_발송을_거절하고_동의를_조회하지_않는다() {
    SubprocessingConsentPolicy policy = openPolicy();
    var gate =
        new OfficeSubprocessingGate(
            mock(OfficeSubprocessingConsentRepository.class),
            policy,
            mock(AdvisoryLock.class),
            "resend");

    assertThat(gate.customerEmailAllowed(1L)).isFalse();
    assertThatThrownBy(() -> gate.requireCustomerEmail(1L))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FEATURE_NOT_OPEN));
    verify(policy, never()).current();
  }

  @Test
  void 메일_공급자_이름은_대소문자와_앞뒤_공백을_무시하고_ses로_본다() {
    for (String provider : new String[] {"SES", "Ses", " ses "}) {
      SubprocessingConsentPolicy policy = openPolicy();
      var gate =
          new OfficeSubprocessingGate(
              mock(OfficeSubprocessingConsentRepository.class),
              policy,
              mock(AdvisoryLock.class),
              provider);

      assertThat(gate.customerEmailAllowed(1L)).isFalse();
      verify(policy).current();
    }
    assertThat(
            new OfficeSubprocessingGate(
                    mock(OfficeSubprocessingConsentRepository.class),
                    openPolicy(),
                    mock(AdvisoryLock.class),
                    "RESEND")
                .customerEmailAllowed(1L))
        .isFalse();
  }

  @Test
  void 메일_공급자가_ses이면_다음_동의_검사로_넘어간다() {
    SubprocessingConsentPolicy policy = openPolicy();
    var gate =
        new OfficeSubprocessingGate(
            mock(OfficeSubprocessingConsentRepository.class),
            policy,
            mock(AdvisoryLock.class),
            "ses");

    assertThat(gate.customerEmailAllowed(1L)).isFalse();
    verify(policy).current();
  }
}
