package com.sairo.be.domain.visit.repository;

import com.sairo.be.global.port.AssistantAssignments;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 담당 판정은 다른 구성원이 담당자로 지정한 방문 조율만 인정한다. 열림 이력이 없거나 열림 이력의 행위자가 담당자 본인인 조율 건은 담당 근거로 보지 않는다. */
@Profile("!migrate")
@Repository
public class JdbcAssistantAssignments implements AssistantAssignments {

  private static final String OPENED_BY_ANOTHER_MEMBER =
      " AND EXISTS (SELECT 1 FROM visit_coordination_status_history h"
          + " WHERE h.coordination_id = vc.id AND h.from_status IS NULL"
          + " AND h.actor_membership_id <> vc.manager_membership_id)";
  private final JdbcClient jdbcClient;

  public JdbcAssistantAssignments(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  @Override
  public boolean isAssignedCustomer(Long officeId, Long membershipId, Long customerId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM visit_coordination vc WHERE vc.office_id = :office"
                + " AND vc.manager_membership_id = :member AND vc.customer_id = :customer"
                + OPENED_BY_ANOTHER_MEMBER
                + ")")
        .param("office", officeId)
        .param("member", membershipId)
        .param("customer", customerId)
        .query(Boolean.class)
        .single();
  }

  @Override
  public boolean isAssignedProperty(Long officeId, Long membershipId, Long propertyId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM visit_candidate_property vcp JOIN visit_coordination vc"
                + " ON vc.id = vcp.coordination_id WHERE vc.office_id = :office"
                + " AND vc.manager_membership_id = :member AND vcp.property_id = :property"
                + OPENED_BY_ANOTHER_MEMBER
                + ")")
        .param("office", officeId)
        .param("member", membershipId)
        .param("property", propertyId)
        .query(Boolean.class)
        .single();
  }
}
