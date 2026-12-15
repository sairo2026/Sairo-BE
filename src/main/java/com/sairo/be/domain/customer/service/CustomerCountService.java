package com.sairo.be.domain.customer.service;

import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.global.support.ExactCountGate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 트랜잭션을 열기 전에 정확한 건수 계산의 중복과 동시 실행을 정리하고, 상한 건수는 바로 읽는다. */
@Profile("!migrate")
@Service
public class CustomerCountService {

  public record Criteria(String keyword, String role, Boolean archived) {}

  private final CustomerQueryService queryService;
  private final ExactCountGate gate;

  public CustomerCountService(CustomerQueryService queryService, ExactCountGate gate) {
    this.queryService = queryService;
    this.gate = gate;
  }

  public BoundedCount count(StaffPrincipal principal, Criteria criteria, Integer limit) {
    if (limit != null) {
      return queryService.countBounded(
          principal, criteria.keyword(), criteria.role(), criteria.archived(), limit);
    }
    if (!CustomerQueryService.filtered(criteria.keyword(), criteria.role())) {
      return BoundedCount.exact(exact(principal, criteria));
    }
    var key =
        new ExactCountGate.Key(
            "customer",
            principal.officeId(),
            new Criteria(
                criteria.keyword() == null || criteria.keyword().isBlank()
                    ? null
                    : criteria.keyword().strip(),
                criteria.role(),
                Boolean.TRUE.equals(criteria.archived())));
    return BoundedCount.exact(gate.count(key, () -> exact(principal, criteria)));
  }

  private long exact(StaffPrincipal principal, Criteria criteria) {
    return queryService.count(principal, criteria.keyword(), criteria.role(), criteria.archived());
  }
}
