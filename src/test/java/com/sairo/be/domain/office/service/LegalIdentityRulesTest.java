package com.sairo.be.domain.office.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.MemberLegalIdentity;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.junit.jupiter.api.Test;

class LegalIdentityRulesTest {

  @Test
  void 승인_본문의_신분_값은_세_가지만_받고_생략하면_비어_있다() {
    assertThat(LegalIdentityRules.parseApprovalStatus(null)).isNull();
    assertThat(LegalIdentityRules.parseApprovalStatus("ASSISTANT"))
        .isEqualTo(MemberLegalIdentity.ASSISTANT);
    assertThat(LegalIdentityRules.parseApprovalStatus("NOT_ASSISTANT"))
        .isEqualTo(MemberLegalIdentity.NOT_ASSISTANT);
    assertThat(LegalIdentityRules.parseApprovalStatus("UNCONFIRMED"))
        .isEqualTo(MemberLegalIdentity.UNCONFIRMED);
    for (String invalid : new String[] {"DEPUTY", "assistant", "", " ASSISTANT", "AGENT"}) {
      assertThatThrownBy(() -> LegalIdentityRules.parseApprovalStatus(invalid))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
    }
  }

  @Test
  void 이미_중개보조원으로_접수된_요청에_중개보조원_아님을_보내면_409다() {
    assertThatThrownBy(
            () ->
                LegalIdentityRules.requireApprovalRoleMatch(
                    MemberLegalIdentity.NOT_ASSISTANT, OfficeMembershipRole.DEPUTY))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.LEGAL_IDENTITY_ROLE_MISMATCH));
    assertThatCode(
            () ->
                LegalIdentityRules.requireApprovalRoleMatch(
                    MemberLegalIdentity.NOT_ASSISTANT, OfficeMembershipRole.AGENT))
        .doesNotThrowAnyException();
    assertThatCode(
            () ->
                LegalIdentityRules.requireApprovalRoleMatch(
                    MemberLegalIdentity.UNCONFIRMED, OfficeMembershipRole.DEPUTY))
        .doesNotThrowAnyException();
    assertThatCode(
            () -> LegalIdentityRules.requireApprovalRoleMatch(null, OfficeMembershipRole.DEPUTY))
        .doesNotThrowAnyException();
  }

  @Test
  void 신분과_역할_조합은_중개보조원은_DEPUTY만_아님은_AGENT만_미확인은_둘_다_받는다() {
    assertAllowed(MemberLegalIdentity.ASSISTANT, OfficeMembershipRole.DEPUTY);
    assertMismatch(MemberLegalIdentity.ASSISTANT, OfficeMembershipRole.AGENT);
    assertAllowed(MemberLegalIdentity.NOT_ASSISTANT, OfficeMembershipRole.AGENT);
    assertMismatch(MemberLegalIdentity.NOT_ASSISTANT, OfficeMembershipRole.DEPUTY);
    assertAllowed(MemberLegalIdentity.UNCONFIRMED, OfficeMembershipRole.AGENT);
    assertAllowed(MemberLegalIdentity.UNCONFIRMED, OfficeMembershipRole.DEPUTY);
  }

  @Test
  void 대표_본인의_행은_어떤_값도_기록하지_않는다() {
    for (MemberLegalIdentity identity : MemberLegalIdentity.values()) {
      assertThatThrownBy(
              () -> LegalIdentityRules.requireRecordable(identity, OfficeMembershipRole.OWNER))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
    }
  }

  @Test
  void 대표_확인은_true일_때만_받는다() {
    assertThatCode(() -> LegalIdentityRules.requireOwnerConfirmed(true)).doesNotThrowAnyException();
    for (Boolean value : new Boolean[] {null, false}) {
      assertThatThrownBy(() -> LegalIdentityRules.requireOwnerConfirmed(value))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
    }
  }

  @Test
  void 승인된_직원의_신분이_미기록이거나_미확인이면_역할과_상관없이_확인_필요다() {
    for (String role : new String[] {"AGENT", "DEPUTY"}) {
      assertThat(LegalIdentityRules.needsConfirmation("APPROVED", role, null)).isTrue();
      assertThat(LegalIdentityRules.needsConfirmation("APPROVED", role, "UNCONFIRMED")).isTrue();
      assertThat(LegalIdentityRules.needsConfirmation("APPROVED", role, "ASSISTANT")).isFalse();
      assertThat(LegalIdentityRules.needsConfirmation("APPROVED", role, "NOT_ASSISTANT")).isFalse();
    }
    assertThat(LegalIdentityRules.needsConfirmation("APPROVED", "OWNER", null)).isFalse();
    assertThat(LegalIdentityRules.needsConfirmation("PENDING", "AGENT", null)).isFalse();
    assertThat(LegalIdentityRules.needsConfirmation("REVOKED", "DEPUTY", null)).isFalse();
  }

  private static void assertAllowed(MemberLegalIdentity identity, OfficeMembershipRole role) {
    assertThatCode(() -> LegalIdentityRules.requireRecordable(identity, role))
        .doesNotThrowAnyException();
  }

  private static void assertMismatch(MemberLegalIdentity identity, OfficeMembershipRole role) {
    assertThatThrownBy(() -> LegalIdentityRules.requireRecordable(identity, role))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.LEGAL_IDENTITY_ROLE_MISMATCH));
  }
}
