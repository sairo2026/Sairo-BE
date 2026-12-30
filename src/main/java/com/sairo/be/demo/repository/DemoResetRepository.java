package com.sairo.be.demo.repository;

import java.util.Collection;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Profile("demo")
@Repository
public class DemoResetRepository {

  private static final String OFFICE_COORDINATIONS =
      "(SELECT id FROM visit_coordination WHERE office_id IN (:offices))";
  private static final String OFFICE_PROPERTIES =
      "(SELECT id FROM property WHERE office_id IN (:offices))";
  private static final String OFFICE_CUSTOMERS =
      "(SELECT id FROM customer WHERE office_id IN (:offices))";
  private static final String OFFICE_CONTRACTS =
      "(SELECT id FROM contract WHERE office_id IN (:offices))";
  private static final String APPROVALS =
      "(SELECT id FROM property_access_approval WHERE property_id IN " + OFFICE_PROPERTIES + ")";
  private static final String REQUESTS =
      "(SELECT id FROM visit_request WHERE coordination_id IN "
          + OFFICE_COORDINATIONS
          + " OR approval_id IN "
          + APPROVALS
          + ")";
  private static final String ITEMS =
      "(SELECT id FROM visit_schedule_item WHERE coordination_id IN " + OFFICE_COORDINATIONS + ")";
  private static final String PROPERTY_LINKS =
      "(SELECT id FROM visit_approver_property_link WHERE approval_id IN " + APPROVALS + ")";
  private static final String CUSTOMER_LINKS =
      "(SELECT id FROM visit_customer_link WHERE coordination_id IN " + OFFICE_COORDINATIONS + ")";
  private static final String CONDITIONS =
      "(SELECT id FROM visit_approver_condition WHERE approval_id IN " + APPROVALS + ")";
  private static final String GRANTS =
      "(SELECT id FROM visit_property_apply_grant WHERE approval_id IN "
          + APPROVALS
          + " OR owner_office_id IN (:offices) OR grantee_office_id IN (:offices))";
  private static final String REVIEWS =
      "(SELECT id FROM visit_review WHERE request_id IN "
          + REQUESTS
          + " OR approval_id IN "
          + APPROVALS
          + " OR schedule_item_id IN "
          + ITEMS
          + ")";
  private static final String NOTIFICATIONS =
      "(SELECT n.id FROM notification n WHERE n.office_id IN (:offices) AND NOT EXISTS"
          + " (SELECT 1 FROM pricing_change_notice pcn WHERE pcn.notification_id = n.id))";

  private static final List<String> STATEMENTS =
      List.of(
          "UPDATE visit_schedule_item SET confirmed_request_id = NULL WHERE id IN " + ITEMS,
          "DELETE FROM visit_review_dispute WHERE review_id IN " + REVIEWS,
          "DELETE FROM visit_review WHERE id IN " + REVIEWS,
          "DELETE FROM visit_selection_trust_snapshot WHERE compared_request_id IN "
              + REQUESTS
              + " OR selection_id IN (SELECT id FROM visit_request_selection WHERE request_id IN "
              + REQUESTS
              + ")",
          "DELETE FROM visit_request_revalidation WHERE request_id IN "
              + REQUESTS
              + " OR condition_id IN "
              + CONDITIONS,
          "DELETE FROM visit_request_selection WHERE request_id IN "
              + REQUESTS
              + " OR approver_link_id IN "
              + PROPERTY_LINKS,
          "DELETE FROM visit_preferred_broker WHERE approval_id IN "
              + APPROVALS
              + " OR source_request_id IN "
              + REQUESTS
              + " OR source_schedule_item_id IN "
              + ITEMS,
          "DELETE FROM visit_request_notice WHERE request_id IN " + REQUESTS,
          "DELETE FROM visit_request_status_history WHERE request_id IN " + REQUESTS,
          "DELETE FROM visit_assistant_notice_log WHERE schedule_item_id IN " + ITEMS,
          "DELETE FROM visit_contact_record WHERE office_id IN (:offices)",
          "DELETE FROM office_subprocessing_consent_event WHERE office_id IN (:offices)",
          "DELETE FROM guest_privacy_consent_event WHERE office_id IN (:offices)",
          "DELETE FROM visit_schedule_item_result_history WHERE schedule_item_id IN " + ITEMS,
          "DELETE FROM visit_request WHERE id IN " + REQUESTS,
          "DELETE FROM visit_schedule_item WHERE id IN " + ITEMS,
          "DELETE FROM visit_confirmation_delivery WHERE coordination_id IN "
              + OFFICE_COORDINATIONS,
          "DELETE FROM visit_property_apply_grant_event WHERE grant_id IN " + GRANTS,
          "DELETE FROM visit_property_apply_grant WHERE id IN " + GRANTS,
          "DELETE FROM visit_candidate_property WHERE coordination_id IN "
              + OFFICE_COORDINATIONS
              + " OR property_id IN "
              + OFFICE_PROPERTIES,
          "DELETE FROM consent_guest_notice_ack WHERE office_id IN (:offices)"
              + " OR customer_link_id IN "
              + CUSTOMER_LINKS
              + " OR approver_property_link_id IN "
              + PROPERTY_LINKS,
          "DELETE FROM visit_customer_time_slot WHERE customer_link_id IN " + CUSTOMER_LINKS,
          "DELETE FROM visit_customer_link WHERE id IN " + CUSTOMER_LINKS,
          "DELETE FROM visit_approver_time_slot WHERE approver_link_id IN"
              + " (SELECT id FROM visit_approver_link WHERE coordination_id IN "
              + OFFICE_COORDINATIONS
              + " OR approval_id IN "
              + APPROVALS
              + ")",
          "DELETE FROM visit_approver_link WHERE coordination_id IN "
              + OFFICE_COORDINATIONS
              + " OR approval_id IN "
              + APPROVALS,
          "DELETE FROM visit_coordination_status_history WHERE coordination_id IN "
              + OFFICE_COORDINATIONS,
          "DELETE FROM visit_coordination WHERE office_id IN (:offices)",
          "DELETE FROM approver_condition_bulk_item WHERE approval_id IN " + APPROVALS,
          "DELETE FROM visit_approver_condition_date_rule WHERE condition_id IN " + CONDITIONS,
          "DELETE FROM visit_approver_condition_window WHERE condition_id IN " + CONDITIONS,
          "DELETE FROM visit_approver_condition WHERE id IN " + CONDITIONS,
          "DELETE FROM visit_approver_property_link WHERE id IN " + PROPERTY_LINKS,
          "DELETE FROM approver_auth_event WHERE approval_id IN " + APPROVALS,
          "DELETE FROM approver_profile_approval WHERE approval_id IN " + APPROVALS,
          "DELETE FROM property_access_time_slot WHERE approval_id IN " + APPROVALS,
          "DELETE FROM property_access_approval WHERE id IN " + APPROVALS,
          "UPDATE contract SET previous_contract_id = NULL, duplicate_of_contract_id = NULL"
              + " WHERE office_id IN (:offices)",
          "DELETE FROM contract_payment_transaction WHERE schedule_id IN"
              + " (SELECT id FROM contract_payment_schedule WHERE contract_id IN "
              + OFFICE_CONTRACTS
              + ")",
          "DELETE FROM contract_payment_schedule WHERE contract_id IN " + OFFICE_CONTRACTS,
          "DELETE FROM contract_fee_transaction WHERE fee_id IN"
              + " (SELECT id FROM contract_fee WHERE contract_id IN "
              + OFFICE_CONTRACTS
              + ")",
          "DELETE FROM contract_fee_revision WHERE fee_id IN"
              + " (SELECT id FROM contract_fee WHERE contract_id IN "
              + OFFICE_CONTRACTS
              + ")",
          "DELETE FROM contract_fee WHERE contract_id IN " + OFFICE_CONTRACTS,
          "DELETE FROM contract_followup_task WHERE contract_id IN " + OFFICE_CONTRACTS,
          "DELETE FROM contract_document WHERE contract_id IN " + OFFICE_CONTRACTS,
          "DELETE FROM contract_revision WHERE contract_id IN " + OFFICE_CONTRACTS,
          "DELETE FROM contract_status_history WHERE contract_id IN " + OFFICE_CONTRACTS,
          "DELETE FROM contract_party WHERE contract_id IN " + OFFICE_CONTRACTS,
          "DELETE FROM contract WHERE office_id IN (:offices)",
          "DELETE FROM task WHERE office_id IN (:offices)",
          "DELETE FROM notification_delivery WHERE notification_id IN " + NOTIFICATIONS,
          "DELETE FROM notification WHERE id IN " + NOTIFICATIONS,
          "DELETE FROM customer_inquiry WHERE office_id IN (:offices)",
          "DELETE FROM record_change_event WHERE office_id IN (:offices)",
          "DELETE FROM customer_property_interest WHERE office_id IN (:offices)",
          "DELETE FROM property_owner_occupant WHERE office_id IN (:offices)",
          "DELETE FROM entity_lifecycle_event WHERE office_id IN (:offices)",
          "DELETE FROM property_field_value WHERE property_id IN " + OFFICE_PROPERTIES,
          "DELETE FROM property_offer WHERE property_id IN " + OFFICE_PROPERTIES,
          "DELETE FROM property_photo WHERE property_id IN " + OFFICE_PROPERTIES,
          "DELETE FROM customer_consultation_revision WHERE consultation_id IN"
              + " (SELECT id FROM customer_consultation WHERE customer_id IN "
              + OFFICE_CUSTOMERS
              + ")",
          "DELETE FROM customer_consultation WHERE customer_id IN " + OFFICE_CUSTOMERS,
          "DELETE FROM customer_demand_region WHERE demand_condition_id IN"
              + " (SELECT id FROM customer_demand_condition WHERE customer_id IN "
              + OFFICE_CUSTOMERS
              + ")",
          "DELETE FROM customer_demand_condition WHERE customer_id IN " + OFFICE_CUSTOMERS,
          "DELETE FROM customer_merge_log WHERE merged_customer_id IN "
              + OFFICE_CUSTOMERS
              + " OR primary_customer_id IN "
              + OFFICE_CUSTOMERS,
          "DELETE FROM customer_visit_preference WHERE office_id IN (:offices)",
          "DELETE FROM property WHERE office_id IN (:offices)",
          "DELETE FROM property_custom_field_definition WHERE office_id IN (:offices)",
          "DELETE FROM property_category WHERE office_id IN (:offices)",
          "DELETE FROM customer WHERE office_id IN (:offices)",
          "DELETE FROM office_customer_intake_default WHERE office_id IN (:offices)",
          "DELETE FROM work_delegation WHERE office_id IN (:offices)",
          "DELETE FROM office_record_scope_history WHERE office_id IN (:offices)",
          "DELETE FROM office_record_scope_member WHERE office_id IN (:offices)",
          "DELETE FROM office_record_scope WHERE office_id IN (:offices)",
          "DELETE FROM recent_record WHERE office_id IN (:offices)",
          "DELETE FROM view_preference WHERE office_id IN (:offices)",
          "DELETE FROM monthly_settlement WHERE office_id IN (:offices)",
          "DELETE FROM monthly_memo WHERE office_id IN (:offices)",
          "DELETE FROM idempotency_record WHERE office_id IN (:offices)",
          "DELETE FROM legal_public_link_access_log WHERE office_id IN (:offices)");

  private final JdbcClient jdbc;

  public DemoResetRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public List<String> photoKeys(Collection<Long> officeIds) {
    return jdbc.sql(
            "SELECT ph.object_key FROM property_photo ph JOIN property p ON p.id = ph.property_id"
                + " WHERE p.office_id IN (:offices)")
        .param("offices", officeIds)
        .query(String.class)
        .list();
  }

  @Transactional
  public void deleteWorkspace(Collection<Long> officeIds) {
    jdbc.sql("SELECT set_config('sairo.privacy_evidence_purge', 'on', true)")
        .query(String.class)
        .single();
    for (String statement : STATEMENTS) {
      jdbc.sql(statement).param("offices", officeIds).update();
    }
  }
}
