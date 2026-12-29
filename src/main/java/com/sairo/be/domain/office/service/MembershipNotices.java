package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.support.KoreanParticles;

final class MembershipNotices {

  private static final String INVITATION_EVENT = "OFFICE_MEMBERSHIP_INVITATION";

  private MembershipNotices() {}

  static String approvalNeeded(String applicantName, OfficeMembershipRole role) {
    return applicantName
        + "님이 "
        + joinRoleWithEuro(role)
        + " 사무소 참여를 요청했습니다. 요청을 확인하고 승인 여부를 정해 주세요.";
  }

  static String invitation(String officeName, OfficeMembershipRole role) {
    return officeName + " 사무소가 " + joinRoleWithEuro(role) + " 초대했습니다. 초대를 확인하고 수락해 주세요.";
  }

  static MailMessage invitationMail(String email, String officeName, String frontendBaseUrl) {
    return new MailMessage(
            email,
            "[사이로] " + officeName + " 사무소에서 초대를 보냈습니다",
            officeName
                + " 사무소가 구성원으로 초대했습니다. 로그인한 뒤 "
                + frontendBaseUrl
                + "/memberships 에서 "
                + MembershipRules.INVITATION_VALIDITY.toDays()
                + "일 안에 수락해 주세요. 이 메일을 받은 주소로 로그인하는 계정에서만 초대가 보입니다.")
        .withEventCode(INVITATION_EVENT);
  }

  static MailMessage invitationBlockedMail(String email, String officeName) {
    return new MailMessage(
            email,
            "[사이로] " + officeName + " 사무소의 초대를 지금은 받을 수 없습니다",
            officeName
                + " 사무소가 구성원으로 초대했지만, 이미 참여 중이거나 확인을 기다리는 사무소가 있어 이 초대를 받을 수 없습니다."
                + " 이 내용은 초대한 사무소에 알리지 않았습니다. 원하지 않는 초대라면 이 메일을 무시해 주세요.")
        .withEventCode(INVITATION_EVENT);
  }

  static String approved(String officeName) {
    return officeLabel(officeName) + "에서 참여를 승인했습니다. 이제 사무소 업무를 이용할 수 있습니다.";
  }

  static String rejected(String officeName) {
    return officeLabel(officeName) + "에서 참여 요청을 거절했습니다. 참여 상태 화면에서 사유를 확인해 주세요.";
  }

  static String suspended(String officeName) {
    return officeLabel(officeName)
        + "에서 접근을 정지했습니다. 정지가 풀릴 때까지 사무소 업무를 이용할 수 없습니다. 자세한 내용은 대표에게 문의해 주세요.";
  }

  static String reinstated(String officeName) {
    return officeLabel(officeName) + "에서 접근 정지를 풀었습니다. 다시 사무소 업무를 이용할 수 있습니다.";
  }

  static String roleChanged(String officeName, OfficeMembershipRole role) {
    String handover =
        role == OfficeMembershipRole.DEPUTY ? " 담당하던 고객, 매물, 업무, 계약은 대표에게 인계되었습니다." : "";
    return officeLabel(officeName) + "에서 회원님의 역할을 " + roleWithEuro(role) + " 바꿨습니다." + handover;
  }

  private static String officeLabel(String officeName) {
    return officeName.endsWith("사무소") ? officeName : officeName + " 사무소";
  }

  private static String joinRoleWithEuro(OfficeMembershipRole role) {
    return KoreanParticles.withEuro(role == OfficeMembershipRole.OWNER ? "대표" : "직원");
  }

  private static String roleWithEuro(OfficeMembershipRole role) {
    return KoreanParticles.withEuro(roleLabel(role));
  }

  private static String roleLabel(OfficeMembershipRole role) {
    return switch (role) {
      case OWNER -> "대표";
      case AGENT -> "직원";
      case DEPUTY -> "중개보조원";
    };
  }
}
