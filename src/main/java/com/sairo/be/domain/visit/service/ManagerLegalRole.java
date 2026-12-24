package com.sairo.be.domain.visit.service;

/** 고객에게 나가는 담당자 법적 신분 표시를 서버가 확인한 값만으로 정한다. 값은 네 가지뿐이다. */
public final class ManagerLegalRole {

  public static final String REPRESENTATIVE_AGENT = "REPRESENTATIVE_AGENT";
  public static final String AFFILIATED_AGENT = "AFFILIATED_AGENT";
  public static final String ASSISTANT = "ASSISTANT";
  public static final String STAFF = "STAFF";

  private ManagerLegalRole() {}

  public static String resolve(
      String membershipRole, boolean rosterQualified, String legalIdentity) {
    if ("OWNER".equals(membershipRole)) {
      return REPRESENTATIVE_AGENT;
    }
    if (rosterQualified) {
      return AFFILIATED_AGENT;
    }
    if ("ASSISTANT".equals(legalIdentity)) {
      return ASSISTANT;
    }
    return STAFF;
  }
}
