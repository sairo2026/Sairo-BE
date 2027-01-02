package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.ops.service.OfficeUsageLevels.Kind;
import com.sairo.be.domain.ops.service.OfficeUsageLevels.Level;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OfficeUsageLevelsTest {

  @Test
  void 정한_값의_80퍼센트부터_가까움이고_정한_값을_넘으면_넘음이다() {
    OfficeUsageLevels levels = new OfficeUsageLevels(80, Map.of(Kind.CUSTOMER, 1_000L));

    assertThat(levels.level(Kind.CUSTOMER, 799L)).isEqualTo(Level.NORMAL);
    assertThat(levels.level(Kind.CUSTOMER, 800L)).isEqualTo(Level.NEAR);
    assertThat(levels.level(Kind.CUSTOMER, 1_000L)).isEqualTo(Level.NEAR);
    assertThat(levels.level(Kind.CUSTOMER, 1_001L)).isEqualTo(Level.OVER);
    assertThat(levels.level(Kind.CUSTOMER, null)).isEqualTo(Level.NOT_COUNTED);
  }

  @Test
  void 정한_값이_없으면_아무리_많아도_경고하지_않는다() {
    OfficeUsageLevels levels = new OfficeUsageLevels(80, Map.of(Kind.CUSTOMER, 0L));

    assertThat(levels.limit(Kind.CUSTOMER)).isNull();
    assertThat(levels.level(Kind.CUSTOMER, Long.MAX_VALUE)).isEqualTo(Level.NO_LIMIT);
    assertThat(levels.level(Kind.TASK, Long.MAX_VALUE)).isEqualTo(Level.NO_LIMIT);
    assertThat(Level.NO_LIMIT.warns()).isFalse();
  }

  @Test
  void 나누어떨어지지_않는_값은_올려_계산하고_큰_값도_넘치지_않는다() {
    OfficeUsageLevels levels =
        new OfficeUsageLevels(80, Map.of(Kind.ACTIVE_USER, 3L, Kind.TASK, Long.MAX_VALUE));

    assertThat(levels.warnFrom(Kind.ACTIVE_USER)).isEqualTo(3L);
    assertThat(levels.warnFrom(Kind.TASK)).isPositive();
    assertThat(levels.level(Kind.TASK, 1L)).isEqualTo(Level.NORMAL);
  }

  @Test
  void 잘못된_설정은_받지_않는다() {
    assertThatThrownBy(() -> new OfficeUsageLevels(0, Map.of()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new OfficeUsageLevels(101, Map.of()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new OfficeUsageLevels(80, Map.of(Kind.TASK, -1L)))
        .isInstanceOf(IllegalStateException.class);
  }
}
