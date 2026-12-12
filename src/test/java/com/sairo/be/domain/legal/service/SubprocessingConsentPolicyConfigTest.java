package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import org.junit.jupiter.api.Test;

class SubprocessingConsentPolicyConfigTest {

  private static final String RESTRICT = "RESTRICT_NEW_CUSTOMER_DATA_WRITES";

  private static SubprocessingConsentPolicy policy(
      boolean enabled, String grace, String policy, String effectiveOn) {
    return new SubprocessingConsentPolicy(
        null, Clock.systemUTC(), enabled, false, grace, policy, false, effectiveOn);
  }

  @Test
  void 제한_정책이_켜져_있으면_이행_종료일과_시행일이_모두_있어야_기동한다() {
    assertThatThrownBy(() -> policy(true, "", RESTRICT, "2026-12-01"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> policy(true, "2027-03-01", RESTRICT, ""))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> policy(true, null, RESTRICT, null))
        .isInstanceOf(IllegalStateException.class);
    assertThat(policy(true, "2027-03-01", RESTRICT, "2026-12-01").restrictsCustomerDataWrites())
        .isTrue();
  }

  @Test
  void 날짜_형식이_틀리면_기동을_실패시킨다() {
    assertThatThrownBy(() -> policy(true, "2027-13-45", RESTRICT, "2026-12-01"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> policy(true, "2027-03-01", RESTRICT, "12/01/2026"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> policy(true, "내일", "UNDECIDED", ""))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void 정책_값은_허용_집합만_받고_오타는_기동을_실패시킨다() {
    assertThatThrownBy(
            () -> policy(true, "2027-03-01", "RESTRICT_NEW_CUSTOMER_DATA_WRITE", "2026-12-01"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> policy(true, "", "", "")).isInstanceOf(IllegalStateException.class);
    assertThat(policy(true, "", "UNDECIDED", "").restrictsCustomerDataWrites()).isFalse();
  }

  @Test
  void 기능이_꺼져_있으면_값이_비거나_틀려도_기동하고_제한하지_않는다() {
    assertThatCode(() -> policy(false, "", RESTRICT, "")).doesNotThrowAnyException();
    assertThatCode(() -> policy(false, "잘못", "오타", "잘못")).doesNotThrowAnyException();
    assertThat(policy(false, "", RESTRICT, "").restrictsCustomerDataWrites()).isFalse();
  }
}
