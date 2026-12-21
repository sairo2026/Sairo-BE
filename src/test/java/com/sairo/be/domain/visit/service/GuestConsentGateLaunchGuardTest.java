package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.junit.jupiter.api.Test;

class GuestConsentGateLaunchGuardTest {

  private final GuestConsentSettings settings = mock(GuestConsentSettings.class);
  private final GuestConsentLedger ledger = mock(GuestConsentLedger.class);
  private final SubprocessingConsentPolicy policy = mock(SubprocessingConsentPolicy.class);
  private final GuestConsentGate gate = new GuestConsentGate(settings, ledger, policy);

  private void configure(boolean launchGuard, boolean enabled, boolean customerEmailGate) {
    when(policy.launchGuard()).thenReturn(launchGuard);
    when(settings.enabled()).thenReturn(enabled);
    when(settings.customerEmailGate()).thenReturn(customerEmailGate);
  }

  private void ledgerReturns(GuestConsentLedger.State state) {
    when(ledger.state(anyLong(), anyLong(), any())).thenReturn(state);
  }

  @Test
  void 출시_가드가_켜져_있고_고객_게이트가_꺼져_있으면_거절하고_원장을_조회하지_않는다() {
    configure(true, true, false);
    ledgerReturns(GuestConsentLedger.State.CONSENTED);

    assertThat(gate.customerEmailAllowed(1L, 2L)).isFalse();
    assertThatThrownBy(() -> gate.requireCustomerEmail(1L, 2L))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FEATURE_NOT_OPEN));
    verify(ledger, never()).state(anyLong(), anyLong(), any());
  }

  @Test
  void 출시_가드가_켜져_있고_선택_동의_기능이_꺼져_있으면_게이트가_켜져_있어도_거절한다() {
    configure(true, false, true);
    ledgerReturns(GuestConsentLedger.State.CONSENTED);

    assertThat(gate.customerEmailAllowed(1L, 2L)).isFalse();
    assertThatThrownBy(() -> gate.requireCustomerEmail(1L, 2L))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FEATURE_NOT_OPEN));
  }

  @Test
  void 출시_가드와_고객_게이트가_모두_켜져_있으면_유효한_동의만_통과한다() {
    configure(true, true, true);

    ledgerReturns(GuestConsentLedger.State.CONSENTED);
    assertThat(gate.customerEmailAllowed(1L, 2L)).isTrue();
    assertThatCode(() -> gate.requireCustomerEmail(1L, 2L)).doesNotThrowAnyException();

    for (GuestConsentLedger.State state :
        new GuestConsentLedger.State[] {
          GuestConsentLedger.State.NOT_CONSENTED,
          GuestConsentLedger.State.WITHDRAWN,
          GuestConsentLedger.State.RECONSENT_REQUIRED
        }) {
      ledgerReturns(state);
      assertThat(gate.customerEmailAllowed(1L, 2L)).isFalse();
      assertThatThrownBy(() -> gate.requireCustomerEmail(1L, 2L))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GUEST_CONSENT_REQUIRED));
    }
  }

  @Test
  void 출시_가드가_꺼져_있으면_게이트가_꺼진_구성은_기존처럼_통과한다() {
    configure(false, false, false);
    ledgerReturns(GuestConsentLedger.State.NOT_CONSENTED);

    assertThat(gate.customerEmailAllowed(1L, 2L)).isTrue();
    assertThatCode(() -> gate.requireCustomerEmail(1L, 2L)).doesNotThrowAnyException();
    verify(ledger, never()).state(anyLong(), anyLong(), any());
  }

  @Test
  void 출시_가드가_꺼져_있고_게이트만_켜져_있으면_기존처럼_동의_상태를_따른다() {
    configure(false, false, true);

    ledgerReturns(GuestConsentLedger.State.CONSENTED);
    assertThat(gate.customerEmailAllowed(1L, 2L)).isTrue();

    ledgerReturns(GuestConsentLedger.State.NOT_CONSENTED);
    assertThat(gate.customerEmailAllowed(1L, 2L)).isFalse();
    assertThatThrownBy(() -> gate.requireCustomerEmail(1L, 2L))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GUEST_CONSENT_REQUIRED));
  }
}
