package com.sairo.be.domain.migration.service;

import java.util.Arrays;
import java.util.List;

public enum ExportTables {
  PROPERTY(
      "매물",
      source(
          "property.csv",
          "SELECT "
              + Columns.PROPERTY
              + " FROM property t WHERE t.office_id = :officeId ORDER BY t.id"),
      source(
          "property_owner_occupant.csv",
          "SELECT "
              + Columns.PROPERTY_OWNER_OCCUPANT
              + " FROM property_owner_occupant t WHERE t.office_id = :officeId ORDER BY t.id"),
      source(
          "property_photo.csv",
          "SELECT t.id, t.property_id, t.description, t.sort_order, t.created_at FROM"
              + " property_photo t JOIN property p ON p.id = t.property_id WHERE p.office_id ="
              + " :officeId ORDER BY t.id")),
  CUSTOMER(
      "고객",
      source(
          "customer.csv",
          "SELECT "
              + Columns.CUSTOMER
              + " FROM customer t WHERE t.office_id = :officeId ORDER BY t.id"),
      source(
          "customer_consultation.csv",
          "SELECT "
              + Columns.CUSTOMER_CONSULTATION
              + " FROM customer_consultation t JOIN customer c ON c.id = t.customer_id"
              + " WHERE c.office_id = :officeId ORDER BY t.id"),
      source(
          "customer_property_interest.csv",
          "SELECT "
              + Columns.CUSTOMER_PROPERTY_INTEREST
              + " FROM customer_property_interest t WHERE t.office_id = :officeId ORDER BY t.id"),
      source(
          "customer_demand_condition.csv",
          "SELECT "
              + Columns.CUSTOMER_DEMAND_CONDITION
              + " FROM customer_demand_condition t JOIN customer c ON c.id = t.customer_id"
              + " WHERE c.office_id = :officeId ORDER BY t.id")),
  CONTRACT(
      "계약",
      source(
          "contract.csv",
          "SELECT "
              + Columns.CONTRACT
              + " FROM contract t WHERE t.office_id = :officeId ORDER BY t.id"),
      source(
          "contract_party.csv",
          "SELECT "
              + Columns.CONTRACT_PARTY
              + " FROM contract_party t JOIN contract c ON c.id = t.contract_id"
              + " WHERE c.office_id = :officeId ORDER BY t.id"),
      source(
          "contract_document.csv",
          "SELECT t.id, t.contract_id, t.contract_revision_id, t.document_type, t.version_no,"
              + " t.supersedes_document_id, t.written_date, t.delivered_date,"
              + " t.date_pending_reason, t.retention_end_date, t.retention_years,"
              + " t.pii_masking_confirmed, t.uploaded_by_membership_id, t.uploaded_at FROM"
              + " contract_document t JOIN contract c ON c.id = t.contract_id WHERE c.office_id ="
              + " :officeId ORDER BY t.id")),
  FEE(
      "수수료",
      source(
          "contract_fee.csv",
          "SELECT "
              + Columns.CONTRACT_FEE
              + " FROM contract_fee t JOIN contract c ON c.id = t.contract_id"
              + " WHERE c.office_id = :officeId ORDER BY t.id"),
      source(
          "contract_fee_transaction.csv",
          "SELECT "
              + Columns.CONTRACT_FEE_TRANSACTION
              + " FROM contract_fee_transaction t JOIN contract_fee f ON f.id = t.fee_id JOIN"
              + " contract c ON c.id = f.contract_id WHERE c.office_id = :officeId ORDER BY t.id")),
  PAYMENT(
      "잔금·지급",
      source(
          "contract_payment_schedule.csv",
          "SELECT "
              + Columns.CONTRACT_PAYMENT_SCHEDULE
              + " FROM contract_payment_schedule t JOIN contract c ON c.id = t.contract_id"
              + " WHERE c.office_id = :officeId ORDER BY t.id"),
      source(
          "contract_payment_transaction.csv",
          "SELECT "
              + Columns.CONTRACT_PAYMENT_TRANSACTION
              + " FROM contract_payment_transaction t JOIN contract_payment_schedule s ON s.id ="
              + " t.schedule_id JOIN contract c ON c.id = s.contract_id WHERE c.office_id ="
              + " :officeId ORDER BY t.id")),
  TASK(
      "업무",
      source(
          "task.csv",
          "SELECT " + Columns.TASK + " FROM task t WHERE t.office_id = :officeId ORDER BY t.id"),
      source(
          "contract_followup_task.csv",
          "SELECT "
              + Columns.CONTRACT_FOLLOWUP_TASK
              + " FROM contract_followup_task t JOIN contract c ON c.id = t.contract_id"
              + " WHERE c.office_id = :officeId ORDER BY t.id")),
  VISIT(
      "방문",
      source(
          "visit_coordination.csv",
          "SELECT "
              + Columns.VISIT_COORDINATION
              + " FROM visit_coordination t WHERE t.office_id = :officeId ORDER BY t.id"),
      source(
          "visit_schedule_item.csv",
          "SELECT "
              + Columns.VISIT_SCHEDULE_ITEM
              + " FROM visit_schedule_item t WHERE t.office_id = :officeId ORDER BY t.id"));

  public record Source(String fileName, String sql) {}

  static final class Columns {

    static final String PROPERTY =
        "t.id, t.office_id, t.category_id, t.name, t.address, t.address_detail, "
            + "t.exclusive_area_sqm, t.supply_area_sqm, t.land_area_sqm, "
            + "t.gross_floor_area_sqm, t.move_in_date, t.move_in_negotiable, "
            + "t.maintenance_fee_amount, t.maintenance_fee_items, t.occupancy_status, "
            + "t.description, t.memo, t.reference_lease_end_date, "
            + "t.reference_lease_end_source, t.managing_membership_id, "
            + "t.duplicate_override_reason, t.registration_stage, t.created_at, "
            + "t.updated_at, t.deleted_at, t.version, t.common_area_sqm, t.building_name, "
            + "t.area_source, t.area_source_date, t.area_source_basis";
    static final String PROPERTY_OWNER_OCCUPANT =
        "t.id, t.office_id, t.property_id, t.customer_id, t.role, t.start_date, "
            + "t.end_date, t.confirmed_by_membership_id, t.confirmed_at, t.created_at";
    static final String CUSTOMER =
        "t.id, t.office_id, t.is_corporation, t.name, t.managing_membership_id, "
            + "t.phone, t.secondary_phone, t.email, t.memo, t.data_source, t.data_purpose, "
            + "t.retention_until, t.deleted_at, t.created_at, t.updated_at, t.version, "
            + "t.processing_basis, t.has_role_relation";
    static final String CUSTOMER_CONSULTATION =
        "t.id, t.customer_id, t.occurred_at, t.author_membership_id, t.content, "
            + "t.consultation_type, t.created_at, t.updated_at, t.version";
    static final String CUSTOMER_PROPERTY_INTEREST =
        "t.id, t.office_id, t.customer_id, t.property_id, t.start_date, t.end_date, "
            + "t.note, t.created_at";
    static final String CUSTOMER_DEMAND_CONDITION =
        "t.id, t.customer_id, t.deal_type, t.category_id, t.price_min, t.price_max, "
            + "t.deposit_min, t.deposit_max, t.rent_min, t.rent_max, t.area_min, t.area_max, "
            + "t.move_in_date, t.created_at, t.office_id, t.ended_at, t.end_reason, "
            + "t.ended_by_membership_id, t.deleted_at, t.deleted_by_membership_id";
    static final String CONTRACT =
        "t.id, t.office_id, t.property_id, t.previous_contract_id, t.deal_type, "
            + "t.managing_membership_id, t.seller_landlord_name, t.seller_landlord_phone, "
            + "t.buyer_tenant_name, t.buyer_tenant_phone, t.signed_date, t.sale_price, "
            + "t.deposit_amount, t.monthly_rent_amount, t.memo, t.balance_due_date, "
            + "t.balance_due_date_pending_reason, t.payment_amount_mismatch_reason, "
            + "t.lease_start_date, t.lease_end_date, t.contract_status, "
            + "t.lease_period_status, t.settlement_status, t.duplicate_of_contract_id, "
            + "t.duplicate_excluded_at, t.duplicate_exclusion_reason, "
            + "t.duplicate_excluded_by_membership_id, t.created_at, t.updated_at, t.version";
    static final String CONTRACT_PARTY =
        "t.id, t.contract_id, t.side, t.sequence_no, t.name, t.phone, t.customer_id, "
            + "t.created_at, t.removed_at";
    static final String CONTRACT_FEE =
        "t.id, t.contract_id, t.payer_type, t.payer_party_id, t.agreed_fee_amount, "
            + "t.vat_included, t.supply_amount, t.tax_amount, t.total_amount, t.billed_at, "
            + "t.due_at, t.created_at";
    static final String CONTRACT_FEE_TRANSACTION =
        "t.id, t.fee_id, t.transaction_type, t.amount, t.actual_date, t.memo, "
            + "t.supersedes_transaction_id, t.correction_reason, "
            + "t.recorded_by_membership_id, t.recorded_at";
    static final String CONTRACT_PAYMENT_SCHEDULE =
        "t.id, t.contract_id, t.installment_type, t.sequence_no, t.scheduled_date, "
            + "t.scheduled_amount, t.created_at";
    static final String CONTRACT_PAYMENT_TRANSACTION =
        "t.id, t.schedule_id, t.actual_amount, t.actual_date, "
            + "t.supersedes_transaction_id, t.confirmed_by_membership_id, t.confirmed_at, "
            + "t.correction_reason";
    static final String TASK =
        "t.id, t.office_id, t.title, t.assignee_membership_id, t.due_date, t.due_time, "
            + "t.related_customer_id, t.related_property_id, t.memo, t.status, "
            + "t.source_type, t.source_id, t.completed_at, t.created_at, t.updated_at, "
            + "t.version";
    static final String CONTRACT_FOLLOWUP_TASK =
        "t.id, t.contract_id, t.task_type, t.report_target, t.report_basis, "
            + "t.report_deadline, t.submitted, t.submitted_at, t.created_at";
    static final String VISIT_COORDINATION =
        "t.id, t.office_id, t.customer_id, t.manager_membership_id, t.status, "
            + "t.period_start_date, t.period_end_date, t.cancelled_at, t.cancel_reason, "
            + "t.reschedule_trigger_type, t.reschedule_reason, t.reschedule_raised_at, "
            + "t.reschedule_approval_id, t.created_at, t.updated_at, t.version";
    static final String VISIT_SCHEDULE_ITEM =
        "t.id, t.coordination_id, t.office_id, t.candidate_property_id, "
            + "t.scheduled_start_at, t.scheduled_end_at, t.sort_order, t.result, "
            + "t.result_recorded_at, t.actual_visited_at, "
            + "t.result_recorded_by_membership_id, t.correction_reason, t.previous_result, "
            + "t.created_at, t.confirmed_request_id, t.travel_starts_at, t.travel_ends_at";

    private Columns() {}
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

  private static Source source(String fileName, String sql) {
    return new Source(fileName, sql);
  }
}
