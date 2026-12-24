package com.sairo.be.domain.office.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class MembershipNoticesTest {

  private static final Map<OfficeMembershipRole, String> ROLE_WITH_PARTICLE =
      Map.of(
          OfficeMembershipRole.OWNER, "대표로",
          OfficeMembershipRole.AGENT, "직원으로",
          OfficeMembershipRole.DEPUTY, "중개보조원으로");

  @Test
  void 모든_역할의_조사_기대값이_정의되어_있다() {
    assertThat(ROLE_WITH_PARTICLE.keySet())
        .containsExactlyInAnyOrder(OfficeMembershipRole.values());
  }

  private static String joinLabel(OfficeMembershipRole role) {
    return role == OfficeMembershipRole.OWNER ? "대표로" : "직원으로";
  }

  @ParameterizedTest
  @EnumSource(OfficeMembershipRole.class)
  void 참여_요청_알림은_직원을_하나의_이름으로_쓴다(OfficeMembershipRole role) {
    assertThat(MembershipNotices.approvalNeeded("김직원", role))
        .startsWith("김직원님이 " + joinLabel(role) + " 사무소 참여를 요청했습니다.")
        .doesNotContain("원로 ");
  }

  @ParameterizedTest
  @EnumSource(OfficeMembershipRole.class)
  void 초대_알림은_직원을_하나의_이름으로_쓴다(OfficeMembershipRole role) {
    assertThat(MembershipNotices.invitation("하늘", role))
        .startsWith("하늘 사무소가 " + joinLabel(role) + " 초대했습니다.")
        .doesNotContain("원로 ");
  }

  @ParameterizedTest
  @EnumSource(OfficeMembershipRole.class)
  void 역할_변경_알림은_역할_이름_받침에_맞는_조사를_쓴다(OfficeMembershipRole role) {
    assertThat(MembershipNotices.roleChanged("하늘공인중개사사무소", role))
        .startsWith("하늘공인중개사사무소에서 회원님의 역할을 " + ROLE_WITH_PARTICLE.get(role) + " 바꿨습니다.")
        .doesNotContain("원로 ");
    assertThat(MembershipNotices.roleChanged("하늘", OfficeMembershipRole.AGENT))
        .contains("직원으로")
        .doesNotContain("공인중개사로");
  }
}
