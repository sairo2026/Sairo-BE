package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ManagerLegalRoleTest {

  private static final Set<String> ALLOWED =
      Set.of("REPRESENTATIVE_AGENT", "AFFILIATED_AGENT", "ASSISTANT", "STAFF");

  @Test
  void 대표_계정은_다른_값과_상관없이_대표로_표시한다() {
    for (String identity : Arrays.asList(null, "ASSISTANT", "NOT_ASSISTANT", "UNCONFIRMED")) {
      for (boolean roster : List.of(true, false)) {
        assertThat(ManagerLegalRole.resolve("OWNER", roster, identity))
            .isEqualTo("REPRESENTATIVE_AGENT");
      }
    }
  }

  @Test
  void 고용명부에_소속공인중개사로_연결된_직원은_소속공인중개사로_표시한다() {
    assertThat(ManagerLegalRole.resolve("AGENT", true, null)).isEqualTo("AFFILIATED_AGENT");
    assertThat(ManagerLegalRole.resolve("AGENT", true, "UNCONFIRMED"))
        .isEqualTo("AFFILIATED_AGENT");
    assertThat(ManagerLegalRole.resolve("DEPUTY", true, "ASSISTANT")).isEqualTo("AFFILIATED_AGENT");
  }

  @Test
  void 대표가_중개보조원으로_기록한_경우에만_중개보조원으로_표시한다() {
    assertThat(ManagerLegalRole.resolve("DEPUTY", false, "ASSISTANT")).isEqualTo("ASSISTANT");
    assertThat(ManagerLegalRole.resolve("AGENT", false, "ASSISTANT")).isEqualTo("ASSISTANT");
  }

  @Test
  void 미기록_미확인_중개보조원_아님은_역할과_상관없이_직원으로_표시한다() {
    for (String role : List.of("AGENT", "DEPUTY")) {
      assertThat(ManagerLegalRole.resolve(role, false, null)).isEqualTo("STAFF");
      assertThat(ManagerLegalRole.resolve(role, false, "UNCONFIRMED")).isEqualTo("STAFF");
      assertThat(ManagerLegalRole.resolve(role, false, "NOT_ASSISTANT")).isEqualTo("STAFF");
      assertThat(ManagerLegalRole.resolve(role, false, "알 수 없는 값")).isEqualTo("STAFF");
    }
    assertThat(ManagerLegalRole.resolve("알 수 없는 역할", false, null)).isEqualTo("STAFF");
  }

  @Test
  void 어떤_조합이든_결과는_네_가지_값_안에_있고_내부_신분_값은_나가지_않는다() {
    for (String role : Arrays.asList("OWNER", "AGENT", "DEPUTY", null, "")) {
      for (String identity :
          Arrays.asList(null, "ASSISTANT", "NOT_ASSISTANT", "UNCONFIRMED", "x")) {
        for (boolean roster : List.of(true, false)) {
          assertThat(ManagerLegalRole.resolve(role, roster, identity)).isIn(ALLOWED);
        }
      }
    }
  }
}
