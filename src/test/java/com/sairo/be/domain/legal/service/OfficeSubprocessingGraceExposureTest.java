package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class OfficeSubprocessingGraceExposureTest {

  private static final LocalDate END = LocalDate.of(2027, 1, 23);

  @Test
  void 출시_가드가_켜지면_이행_종료일을_응답에_내리지_않는다() {
    assertThat(OfficeSubprocessingConsentService.exposedGraceEndsOn(true, Optional.of(END)))
        .isEmpty();
  }

  @Test
  void 출시_가드가_꺼지면_설정된_이행_종료일을_그대로_내린다() {
    assertThat(OfficeSubprocessingConsentService.exposedGraceEndsOn(false, Optional.of(END)))
        .contains(END);
  }

  @Test
  void 출시_가드가_켜지면_종료일_이전이어도_이행_기간이_아니다() {
    assertThat(
            OfficeSubprocessingConsentService.graceActive(
                true, Optional.of(END), LocalDate.of(2026, 12, 24)))
        .isFalse();
  }

  @Test
  void 출시_가드가_꺼지면_종료일_당일까지_이행_기간이다() {
    assertThat(OfficeSubprocessingConsentService.graceActive(false, Optional.of(END), END))
        .isTrue();
    assertThat(
            OfficeSubprocessingConsentService.graceActive(false, Optional.of(END), END.plusDays(1)))
        .isFalse();
  }

  @Test
  void 종료일이_없으면_이행_기간이_아니다() {
    assertThat(
            OfficeSubprocessingConsentService.graceActive(
                false, Optional.empty(), LocalDate.of(2026, 12, 24)))
        .isFalse();
  }
}
