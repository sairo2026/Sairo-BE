package com.sairo.be.global.port;

/** 매물·거래제안·담당자 변경을 외부 광고 기록에 반영하는 포트다. 매물 행을 잠근 트랜잭션 안에서 부른다. */
public interface PropertyAdHooks {

  void propertyChanged(Long officeId, Long propertyId);
}
