package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.global.support.ExactCountGate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 트랜잭션을 열기 전에 조건을 검증하고 정확한 건수 계산의 중복과 동시 실행을 정리하며, 상한 건수는 바로 읽는다. */
@Profile("!migrate")
@Service
public class PropertyCountService {

  private final PropertyQueryService queryService;
  private final ExactCountGate gate;

  public PropertyCountService(PropertyQueryService queryService, ExactCountGate gate) {
    this.queryService = queryService;
    this.gate = gate;
  }

  public BoundedCount count(StaffPrincipal principal, PropertyListRequest request, Integer limit) {
    var filter = PropertyQueryService.toFilter(request);
    if (limit != null) {
      return queryService.countBounded(principal, request, limit);
    }
    if (filter.unfiltered()) {
      return BoundedCount.exact(
          ExactCountGate.translateCanceled(() -> queryService.count(principal, request)));
    }
    var key = new ExactCountGate.Key("property", principal.officeId(), filter.withoutSort());
    return BoundedCount.exact(
        gate.countWithTime(key, () -> queryService.count(principal, request)));
  }
}
