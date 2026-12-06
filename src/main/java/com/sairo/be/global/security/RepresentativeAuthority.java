package com.sairo.be.global.security;

/** 두 운영자 승인 절차에서 결정자가 상대 당사자와 같을 때 대표 단독 결정으로 마칠 수 있는지 판단한다. */
public interface RepresentativeAuthority {

  String DECISION_ACTION = "REPRESENTATIVE_DECISION";

  /**
   * 결정자가 상대 당사자 누구와도 다르면 그대로 허용한다. 같은 사람이 있으면 결정자가 지금 활성 대표이고 현재 세션에 유효한 재인증이 있을 때만 허용하며, 실제 운영자
   * ID로 대표 결정 감사 기록을 남긴다. 대표가 아니면 false이고 대표인데 재인증이 없으면 재인증 필요 오류를 던진다.
   */
  boolean permitsDecision(
      long actorId, String action, String targetType, Long targetId, Long... counterparties);

  /** 결정자가 지금 활성 대표인지 운영자 계정 행을 공유 잠금으로 잡고 확인한다. */
  boolean holds(long operatorId);
}
