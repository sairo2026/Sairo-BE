package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ContractFollowupSettingsTest {

  @Test
  void 꺼져_있으면_시작일_없이_뜨고_켜면_정한_날부터_시작한다() {
    assertThat(new ContractFollowupSettings(false, "").extended()).isFalse();
    assertThat(new ContractFollowupSettings(true, " 2027-01-31 ").from())
        .isEqualTo(LocalDate.of(2027, 1, 31));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "2027-02-30", "내일"})
  void 켰는데_시작일이_없거나_틀리면_뜨지_않는다(String from) {
    assertThatThrownBy(() -> new ContractFollowupSettings(true, from))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sairo.contract.followup-extended-from");
  }
}
