package com.sairo.be.domain.migration.service;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

public enum ExportTables {
  PROPERTY(
      "매물",
      office(
          "property",
          "id, category_id, name, address, address_detail, exclusive_area_sqm, supply_area_sqm,"
              + " land_area_sqm, gross_floor_area_sqm, move_in_date,"
              + " move_in_negotiable, maintenance_fee_amount, maintenance_fee_items,"
              + " occupancy_status, description, memo, reference_lease_end_date,"
              + " reference_lease_end_source, managing_membership_id, duplicate_override_reason,"
              + " registration_stage, created_at, updated_at, deleted_at, common_area_sqm,"
              + " building_name, area_source, area_source_date, area_source_basis"),
      child(
          "property_offer",
          "id, property_id, deal_type, status, sale_price, deposit_amount, monthly_rent_amount,"
              + " premium_amount, created_at, updated_at",
          " JOIN property p ON p.id = t.property_id",
          "p"),
      reference("property_category", "id, code, name, is_system, active, created_at"),
      reference(
          "property_custom_field_definition",
          "id, category_id, field_name, field_type, number_kind, unit, min_value, max_value,"
              + " active, created_at"),
      child(
          "property_field_value",
          "id, property_id, field_definition_id, value_text, value_number, value_boolean,"
              + " value_date, is_archived, created_at",
          " JOIN property p ON p.id = t.property_id",
          "p"),
      child(
          "property_owner_occupant",
          "id, property_id, customer_id, role, start_date, end_date, confirmed_by_membership_id,"
              + " confirmed_at, created_at",
          " JOIN property p ON p.id = t.property_id",
          "p"),
      child(
          "property_photo",
          "id, property_id, description, sort_order, created_at",
          " JOIN property p ON p.id = t.property_id",
          "p")),
  CUSTOMER(
      "고객",
      office(
          "customer",
          "id, is_corporation, name, managing_membership_id, phone, secondary_phone, email, memo,"
              + " data_source, data_purpose, retention_until, deleted_at, created_at,"
              + " updated_at, processing_basis"),
      child(
          "customer_consultation",
          "id, customer_id, occurred_at, author_membership_id, content, consultation_type,"
              + " created_at, updated_at, contact_method",
          " JOIN customer c ON c.id = t.customer_id",
          "c"),
      child(
          "customer_property_interest",
          "id, customer_id, property_id, start_date, end_date, note, created_at",
          " JOIN customer c ON c.id = t.customer_id",
          "c"),
      child(
              "customer_demand_condition",
              "id, customer_id, deal_type, category_id, price_min, price_max, deposit_min,"
                  + " deposit_max, rent_min, rent_max, area_min, area_max, move_in_date,"
                  + " created_at, ended_at, end_reason, ended_by_membership_id",
              " JOIN customer c ON c.id = t.customer_id",
              "c")
          .where(" AND t.deleted_at IS NULL"),
      child(
              "customer_demand_region",
              "id, demand_condition_id, region_name",
              " JOIN customer_demand_condition d ON d.id = t.demand_condition_id"
                  + " JOIN customer c ON c.id = d.customer_id",
              "c")
          .where(" AND d.deleted_at IS NULL"),
      child(
              "customer_inquiry",
              "id, customer_id, role, title, demand_condition_id, property_id, status, status_note,"
                  + " visit_method, status_changed_at, created_by_membership_id, created_at,"
                  + " updated_at",
              " JOIN customer c ON c.id = t.customer_id",
              "c")
          .onlyIfFilled(),
      child(
              "customer_contact_hours",
              "customer_id, windows, note, updated_at",
              " JOIN customer c ON c.id = t.customer_id",
              "c")
          .onlyIfFilled()),
  CONTRACT(
      "계약",
      office(
          "contract",
          "id, property_id, previous_contract_id, deal_type, managing_membership_id,"
              + " seller_landlord_name, seller_landlord_phone, buyer_tenant_name,"
              + " buyer_tenant_phone, signed_date, sale_price, deposit_amount,"
              + " monthly_rent_amount, memo, balance_due_date, balance_due_date_pending_reason,"
              + " payment_amount_mismatch_reason, lease_start_date, lease_end_date,"
              + " contract_status, lease_period_status, settlement_status,"
              + " duplicate_of_contract_id, duplicate_excluded_at, duplicate_exclusion_reason,"
              + " created_at, updated_at"),
      ofContract(
          "contract_party",
          "id, contract_id, side, sequence_no, name, phone, customer_id, created_at, removed_at"),
      ofContract(
          "contract_document",
          "id, contract_id, contract_revision_id, document_type, version_no,"
              + " supersedes_document_id, written_date, delivered_date, date_pending_reason,"
              + " retention_end_date, retention_years, pii_masking_confirmed,"
              + " uploaded_by_membership_id, uploaded_at")),
  FEE(
      "수수료",
      ofContract(
          "contract_fee",
          "id, contract_id, payer_type, payer_party_id, agreed_fee_amount, vat_included,"
              + " supply_amount, tax_amount, total_amount, billed_at, due_at, created_at"),
      child(
          "contract_fee_transaction",
          "id, fee_id, transaction_type, amount, actual_date, memo, supersedes_transaction_id,"
              + " correction_reason, recorded_by_membership_id, recorded_at",
          " JOIN contract_fee f ON f.id = t.fee_id JOIN contract c ON c.id = f.contract_id",
          "c")),
  PAYMENT(
      "잔금·지급",
      ofContract(
          "contract_payment_schedule",
          "id, contract_id, installment_type, sequence_no, scheduled_date, scheduled_amount,"
              + " created_at"),
      child(
          "contract_payment_transaction",
          "id, schedule_id, actual_amount, actual_date, supersedes_transaction_id,"
              + " confirmed_by_membership_id, confirmed_at, correction_reason",
          " JOIN contract_payment_schedule s ON s.id = t.schedule_id"
              + " JOIN contract c ON c.id = s.contract_id",
          "c")),
  TASK(
      "업무",
      office(
          "task",
          "id, title, assignee_membership_id, due_date, due_time, related_customer_id,"
              + " related_property_id, memo, status, completed_at, created_at, updated_at,"
              + " auto_completed_at, task_kind, importance"),
      ofContract(
          "contract_followup_task",
          "id, contract_id, task_type, report_target, report_basis, report_deadline, submitted,"
              + " submitted_at, created_at")),
  VISIT(
      "방문",
      office(
          "visit_coordination",
          "id, customer_id, manager_membership_id, status, period_start_date, period_end_date,"
              + " cancelled_at, cancel_reason, reschedule_trigger_type, reschedule_reason,"
              + " reschedule_raised_at, created_at, updated_at"),
      child(
          "visit_candidate_property",
          "id, coordination_id, property_id, sort_order, visit_duration_minutes,"
              + " travel_duration_minutes, suggested_start_at",
          " JOIN visit_coordination v ON v.id = t.coordination_id",
          "v"),
      child(
          "visit_schedule_item",
          "id, coordination_id, candidate_property_id, scheduled_start_at, scheduled_end_at,"
              + " sort_order, result, result_recorded_at,"
              + " actual_visited_at, result_recorded_by_membership_id, correction_reason,"
              + " previous_result, created_at, travel_starts_at, travel_ends_at",
          " JOIN visit_coordination v ON v.id = t.coordination_id",
          "v"));

  public record Source(
      String table,
      List<String> columns,
      String joins,
      String owner,
      String condition,
      boolean reference,
      boolean skippedWhenEmpty) {

    public String fileName() {
      return table + ".csv";
    }

    public Source where(String extra) {
      return new Source(table, columns, joins, owner, extra, reference, skippedWhenEmpty);
    }

    private Source onlyIfFilled() {
      return new Source(table, columns, joins, owner, condition, reference, true);
    }

    public String sql(boolean from, boolean until) {
      String select =
          "SELECT "
              + columns.stream().map(column -> "t." + column).collect(Collectors.joining(", "))
              + " FROM "
              + table
              + " t"
              + joins;
      if (reference) {
        return select + " WHERE t.office_id = :officeId OR t.office_id IS NULL ORDER BY t.id";
      }
      return select
          + " WHERE "
          + owner
          + ".office_id = :officeId"
          + (from ? " AND " + owner + ".created_at >= :from" : "")
          + (until ? " AND " + owner + ".created_at < :until" : "")
          + condition
          + " ORDER BY t."
          + columns.getFirst();
    }
  }

  private final String label;
  private final List<Source> sources;

  ExportTables(String label, Source... sources) {
    this.label = label;
    this.sources = List.of(sources);
  }

  public String label() {
    return label;
  }

  public List<Source> sources() {
    return sources;
  }

  public static boolean isKnown(String code) {
    return Arrays.stream(values()).anyMatch(table -> table.name().equals(code));
  }

  public static Source sourceOf(String table) {
    return Arrays.stream(values())
        .flatMap(value -> value.sources.stream())
        .filter(source -> source.table().equals(table))
        .findFirst()
        .orElseThrow();
  }

  private static Source office(String table, String columns) {
    return child(table, columns, "", "t");
  }

  private static Source ofContract(String table, String columns) {
    return child(table, columns, " JOIN contract c ON c.id = t.contract_id", "c");
  }

  private static Source child(String table, String columns, String joins, String owner) {
    return new Source(table, List.of(columns.split(", ")), joins, owner, "", false, false);
  }

  private static Source reference(String table, String columns) {
    return new Source(table, List.of(columns.split(", ")), "", "t", "", true, false);
  }
}
