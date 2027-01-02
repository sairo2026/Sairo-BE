package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.service.ExportTables;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ExportCoverageIntegrationTest extends ExportIntegrationTestBase {

  private static final Set<String> VISIT_PROCESS_TABLES =
      Set.of(
          "approver_auth_event",
          "approver_condition_bulk_item",
          "approver_profile_approval",
          "consent_guest_notice_ack",
          "guest_email_delivery_feedback",
          "guest_email_suppression",
          "guest_privacy_consent_event",
          "guest_privacy_followup",
          "guest_privacy_notice_confirmation",
          "legal_guest_privacy_intake",
          "legal_notice_confirmation",
          "legal_public_link_access_log",
          "property_access_approval",
          "property_access_time_slot",
          "visit_approver_condition",
          "visit_approver_condition_date_rule",
          "visit_approver_condition_window",
          "visit_approver_link",
          "visit_approver_property_link",
          "visit_approver_time_slot",
          "visit_assistant_notice_log",
          "visit_confirmation_delivery",
          "visit_contact_record",
          "visit_coordination_status_count",
          "visit_coordination_status_history",
          "visit_customer_link",
          "visit_customer_time_slot",
          "visit_preferred_broker",
          "visit_property_apply_grant",
          "visit_property_apply_grant_event",
          "visit_request",
          "visit_request_notice",
          "visit_request_revalidation",
          "visit_request_selection",
          "visit_request_status_history",
          "visit_review",
          "visit_review_dispute",
          "visit_schedule_item_result_history",
          "visit_selection_trust_snapshot");

  private static final Set<String> BILLING_TABLES =
      Set.of(
          "archive_grant",
          "billing_charge_attempt",
          "billing_customer",
          "billing_flat_rate_contract",
          "billing_flat_rate_paid_consent",
          "billing_flat_rate_quote",
          "billing_general_flat_rate_evidence",
          "billing_internal_test_annotation",
          "billing_internal_test_office_event",
          "billing_invoice",
          "billing_launch_paid_promotion_benefit",
          "billing_launch_paid_promotion_benefit_failure",
          "billing_launch_paid_promotion_claim",
          "billing_launch_paid_promotion_refund_closure",
          "billing_launch_paid_promotion_withdrawal",
          "billing_launch_promotion_enrollment",
          "billing_launch_trial_entitlement",
          "billing_legal_withdrawal_case",
          "billing_legal_withdrawal_evidence",
          "billing_live_office_opening_event",
          "billing_office_seat_fence",
          "billing_office_seat_term",
          "billing_pending_key_deletion",
          "billing_reconciliation_entry",
          "billing_retired_key",
          "billing_start_customer_agreement",
          "billing_withdrawal_original",
          "billing_withdrawal_original_hold",
          "billing_withdrawal_original_review",
          "billing_withdrawal_retention_schedule",
          "pricing_change_notice",
          "promotion_grant",
          "promotion_period",
          "refund_request",
          "return_grant",
          "subscription",
          "subscription_cancellation",
          "subscription_purchase_consent",
          "tax_document",
          "tax_invoice_recipient");

  private static final Set<String> OFFICE_PROCESS_TABLES =
      Set.of(
          "application_mail_feedback",
          "bulk_job",
          "bulk_job_item",
          "consent_notice_delivery",
          "contract_fee_revision",
          "contract_notice_timing",
          "contract_revision",
          "contract_status_history",
          "customer_consultation_revision",
          "customer_exact_phone_pair",
          "customer_exact_search_row",
          "customer_inquiry_event",
          "customer_merge_log",
          "customer_summary_count",
          "customer_summary_delta",
          "customer_visit_preference",
          "deletion_queue",
          "demand_match_exclusion",
          "employment_roster",
          "enterprise_lead_status_history",
          "enterprise_quote",
          "enterprise_quote_acceptance_evidence",
          "entity_lifecycle_event",
          "export_audit_event",
          "export_job",
          "export_schedule",
          "idempotency_record",
          "import_batch",
          "import_mapping_item",
          "import_mapping_version",
          "import_permission_event",
          "import_record_link",
          "import_row_result",
          "import_session",
          "import_support_request",
          "import_upload",
          "import_upload_part",
          "internal_test_office_application",
          "mobile_device",
          "monthly_memo",
          "monthly_settlement",
          "notification",
          "notification_delivery",
          "office_change_request",
          "office_customer_intake_default",
          "office_export_table_policy",
          "office_membership",
          "office_membership_status_history",
          "office_owner_transfer",
          "office_subprocessing_consent_event",
          "ops_approval_request",
          "ops_raw_access_grant",
          "privacy_request",
          "privacy_request_event",
          "property_active_count",
          "property_exact_search_row",
          "quick_record",
          "recent_record",
          "stored_file_retention",
          "stored_file_retention_event",
          "support_inquiry",
          "support_inquiry_attachment",
          "support_inquiry_message",
          "system_job_run",
          "terms_agreement",
          "view_preference",
          "work_assignment_event",
          // 대표가 별도 이력 API로 조회하는 업무 절차 정보다. 고객·매물 원자료는 기존 반환 범위에 남는다.
          "work_edit_event",
          "work_share");

  private static Set<String> exported() {
    return Arrays.stream(ExportTables.values())
        .flatMap(table -> table.sources().stream())
        .map(ExportTables.Source::table)
        .collect(Collectors.toSet());
  }

  private static String csv(Map<String, byte[]> files, String table) {
    byte[] content = files.get("data/" + table + ".csv");
    return content == null ? "" : new String(content, StandardCharsets.UTF_8);
  }

  @Test
  void 사무소_자료_표가_새로_생기면_내보낼지_정해야_한다() {
    Set<String> tables = exported();
    Set<String> office =
        new HashSet<>(
            jdbcTemplate.queryForList(
                """
                WITH RECURSIVE linked(oid) AS (
                  SELECT c.oid FROM pg_class c
                   WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
                     AND (c.relname = ANY (string_to_array(?, ','))
                       OR EXISTS (SELECT FROM pg_attribute a WHERE a.attrelid = c.oid
                                     AND a.attname = 'office_id' AND NOT a.attisdropped))
                  UNION
                  SELECT k.conrelid FROM pg_constraint k JOIN linked l ON l.oid = k.confrelid
                   WHERE k.contype = 'f'
                )
                SELECT c.relname FROM linked l JOIN pg_class c ON c.oid = l.oid
                """,
                String.class,
                String.join(",", tables)));
    Set<String> notExported =
        Stream.of(VISIT_PROCESS_TABLES, BILLING_TABLES, OFFICE_PROCESS_TABLES)
            .flatMap(Set::stream)
            .collect(Collectors.toSet());

    office.removeAll(tables);
    assertThat(office).isEqualTo(notExported);
  }

  @Test
  void 희망_지역과_매물_가격과_직접_만든_항목도_내보낸다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    insertDetails(owner.office().getId(), owner.membership().getId(), "합성우리");
    insertDetails(other.office().getId(), other.membership().getId(), "합성남의");
    grantStepUp(cookie);

    for (String body : List.of(tablesBody("CUSTOMER", "PROPERTY"), "{\"scope\":\"FULL\"}")) {
      Map<String, byte[]> files = unzipExport(createExport(cookie, body));
      assertThat(csv(files, "customer_demand_region")).contains("합성우리동").doesNotContain("합성남의");
      assertThat(csv(files, "property_offer")).contains("SALE", "510000000");
      assertThat(csv(files, "property_category"))
          .contains("합성우리분류", "APARTMENT")
          .doesNotContain("합성남의");
      assertThat(csv(files, "property_custom_field_definition"))
          .contains("합성우리항목")
          .doesNotContain("합성남의");
      assertThat(csv(files, "property_field_value")).contains("합성우리값").doesNotContain("합성남의");
    }
  }

  @Test
  void 삭제한_희망_조건과_그_지역은_내보내지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    insertDetails(office, member, "합성남김");
    insertDetails(office, member, "합성삭제");
    Long deleted =
        jdbcTemplate.queryForObject(
            "UPDATE customer_demand_condition d SET deleted_at = now() FROM customer c"
                + " WHERE c.id = d.customer_id AND c.office_id = ? AND c.name = '합성삭제고객'"
                + " RETURNING d.id",
            Long.class,
            office);
    grantStepUp(cookie);

    for (String body : List.of(tablesBody("CUSTOMER"), "{\"scope\":\"FULL\"}")) {
      Map<String, byte[]> files = unzipExport(createExport(cookie, body));
      assertThat(csv(files, "customer_demand_region")).contains("합성남김동").doesNotContain("합성삭제");
      assertThat(csv(files, "customer_demand_condition").lines().filter(line -> !line.isBlank()))
          .hasSize(2)
          .noneMatch(
              line -> line.startsWith(deleted + ",") || line.contains("\"" + deleted + "\""));
    }
  }

  @Test
  void 고객_문의와_연락_가능_시간은_적은_사무소의_파일에만_넣는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    Cookie empty = cookieOf(other);
    insertInquiry(owner.office().getId(), owner.membership().getId(), "합성우리");
    insertCustomer(other.office().getId(), other.membership().getId(), "합성남의고객");
    grantStepUp(cookie);
    grantStepUp(empty);

    for (String body : List.of(tablesBody("CUSTOMER"), "{\"scope\":\"FULL\"}")) {
      Map<String, byte[]> files = unzipExport(createExport(cookie, body));
      assertThat(csv(files, "customer_inquiry")).contains("합성우리문의", "합성우리메모", "ON_HOLD");
      assertThat(csv(files, "customer_contact_hours")).contains("합성우리시간", "09:00");
      if (body.contains("FULL")) {
        assertThat(text(files, "field_dictionary.csv"))
            .contains("customer_inquiry,status_note", "customer_contact_hours,windows");
        assertThat(text(files, "relations.csv"))
            .contains("customer_inquiry,customer_id,customer,id");
        assertThat(text(files, "manifest.json")).contains("data/customer_inquiry.csv");
      }

      Map<String, byte[]> without = unzipExport(createExport(empty, body));
      assertThat(csv(without, "customer")).contains("합성남의고객").doesNotContain("합성우리");
      assertThat(without)
          .doesNotContainKeys("data/customer_inquiry.csv", "data/customer_contact_hours.csv");
      if (body.contains("FULL")) {
        for (String name : List.of("field_dictionary.csv", "relations.csv", "manifest.json")) {
          assertThat(text(without, name))
              .as(name)
              .doesNotContain("customer_inquiry", "customer_contact_hours");
        }
      }
    }
  }

  private static String text(Map<String, byte[]> files, String name) {
    return new String(files.get(name), StandardCharsets.UTF_8);
  }

  private void insertInquiry(long office, long member, String name) {
    long customer = insertCustomer(office, member, name + "고객");
    jdbcTemplate.update(
        "INSERT INTO customer_inquiry (office_id, customer_id, role, title, status, status_note,"
            + " status_changed_at, created_by_membership_id, created_at, updated_at) VALUES (?, ?,"
            + " 'DEMAND', ?, 'ON_HOLD', ?, now(), ?, now(), now())",
        office,
        customer,
        name + "문의",
        name + "메모",
        member);
    jdbcTemplate.update(
        "INSERT INTO customer_contact_hours (customer_id, office_id, windows, note, updated_at)"
            + " VALUES (?, ?, '[{\"start\":\"09:00\"}]', ?, now())",
        customer,
        office,
        name + "시간");
  }

  private void insertDetails(long office, long member, String name) throws Exception {
    long customer = insertCustomer(office, member, name + "고객");
    jdbcTemplate.update(
        "WITH d AS (INSERT INTO customer_demand_condition (customer_id, deal_type)"
            + " VALUES (?, 'SALE') RETURNING id) INSERT INTO customer_demand_region"
            + " (demand_condition_id, region_name) SELECT id, ? FROM d",
        customer,
        name + "동");
    Long category =
        jdbcTemplate.queryForObject(
            "INSERT INTO property_category (office_id, code, name) VALUES (?, ?, ?) RETURNING id",
            Long.class,
            office,
            "CUSTOM_" + customer,
            name + "분류");
    Long property =
        jdbcTemplate.queryForObject(
            "INSERT INTO property (office_id, category_id, name) VALUES (?, ?, ?) RETURNING id",
            Long.class,
            office,
            category,
            name + "매물");
    insertOffer(property, "SALE", "AVAILABLE", 510_000_000L, null, null);
    jdbcTemplate.update(
        "WITH d AS (INSERT INTO property_custom_field_definition (category_id, office_id,"
            + " field_name, field_type) VALUES (?, ?, ?, 'TEXT') RETURNING id)"
            + " INSERT INTO property_field_value (property_id, field_definition_id, value_text)"
            + " SELECT ?, id, ? FROM d",
        category,
        office,
        name + "항목",
        property,
        name + "값");
  }
}
