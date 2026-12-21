package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.BoundedCount;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 트랜잭션을 열기 전에 조건을 검증하고 상한 건수를 바로 읽는다. 정확한 건수는 건수 작업 API가 따로 센다. */
@Profile("!migrate")
@Service
public class PropertyCountService {

  private final PropertyQueryService queryService;

  public PropertyCountService(PropertyQueryService queryService) {
    this.queryService = queryService;
  }

  public BoundedCount count(StaffPrincipal principal, PropertyListRequest request, Integer limit) {
    return queryService.countBounded(
        principal, request, limit == null ? BoundedCount.MAX_LIMIT : limit);
  }
}
