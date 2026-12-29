package com.sairo.be.global.port;

/** 광고를 고치거나 내려야 할 때 담당자의 홈 업무를 다루는 포트다. 사용자가 끝내거나 지운 업무는 되살리지 않는다. */
public interface AdWorkTasks {

  Long open(Long officeId, Long assigneeMembershipId, Long propertyId, String title);

  boolean retitle(Long officeId, Long taskId, String title);

  boolean reassign(Long officeId, Long taskId, Long fromMembershipId, Long toMembershipId);

  void complete(Long officeId, Long taskId);
}
