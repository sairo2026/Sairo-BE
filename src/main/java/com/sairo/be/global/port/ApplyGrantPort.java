package com.sairo.be.global.port;

import java.util.Optional;
import java.util.Set;

public interface ApplyGrantPort {

  Optional<Long> findActiveGrantId(
      Long granteeOfficeId, Long granteeMembershipId, Long approvalId, Long propertyId);

  /** 매물 행을 잠그기 전에 불러 보관에 필요한 구성원·승인·신청 허용·조율을 방문 잠금 순서로 잠그고 잠근 허용을 돌려준다. */
  Set<Long> lockForArchive(Long ownerOfficeId, Long propertyId);

  /**
   * 매물이 보관될 때 그 매물의 활성 신청 허용을 시스템 회수하고 허용 근거 신청 대기 신청을 상태 이력과 알림을 남겨 종결한다. 호출자의 트랜잭션 안에서만 부른다.
   *
   * @return 회수한 허용 수
   */
  int revokeForArchivedProperty(Long propertyId, Set<Long> lockedGrantIds);
}
