package com.sairo.be.domain.ops.service;

/**
 * 출시 유료 프로모션 정책과 특별 혜택 발급 제어 개정의 승인자 판정이다. DB 함수 billing_promotion_approval_allowed와 같은 규칙이어야 한다.
 * 승인 권한 모델이 바뀌면 두 곳을 함께 바꾼다.
 */
public final class PromotionApprovalRule {

  private PromotionApprovalRule() {}

  public static boolean allowed(Long proposer, long approver) {
    return proposer != null && proposer != approver;
  }
}
