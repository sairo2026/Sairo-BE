package com.sairo.be.domain.office.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.domain.office.repository.MembershipRecordRepository.Row;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class MembershipRulesTest {

  private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");

  private static Row invite(OfficeMembershipStatus status, Instant expiresAt) {
    return new Row(
        1L,
        10L,
        20L,
        OfficeMembershipRole.AGENT,
        status,
        OfficeRequestSource.INVITE,
        null,
        expiresAt,
        null,
        null,
        null,
        null,
        null,
        null,
        NOW.minus(Duration.ofDays(8)),
        NOW.minus(Duration.ofDays(8)),
        1L,
        null,
        null,
        null);
  }

  @Test
  void 초대_링크_유효기간은_7일이다() {
    assertThat(MembershipRules.INVITATION_VALIDITY).isEqualTo(Duration.ofDays(7));
  }

  @Test
  void 초대의_만료_시각은_초대에_저장된_값이고_그_시각이_되면_만료다() {
    Row alive = invite(OfficeMembershipStatus.PENDING, NOW.plusSeconds(1));
    Row boundary = invite(OfficeMembershipStatus.PENDING, NOW);

    assertThat(MembershipRules.expiresAt(alive)).isEqualTo(NOW.plusSeconds(1));
    assertThat(MembershipRules.isExpiredPending(alive, NOW)).isFalse();
    assertThat(MembershipRules.isExpiredPending(boundary, NOW)).isTrue();
  }

  @Test
  void 만료된_초대는_충돌_오류로_거절한다() {
    Row expired = invite(OfficeMembershipStatus.PENDING, NOW.minusSeconds(1));

    BusinessException error =
        catchThrowableOfType(
            BusinessException.class, () -> MembershipRules.requireLivePending(expired, NOW));

    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.INVALID_TRANSITION);
  }
}
