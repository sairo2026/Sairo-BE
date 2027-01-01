package com.sairo.be.global.security.scope;

import static com.sairo.be.global.security.scope.RecordScope.Level.EDIT;
import static com.sairo.be.global.security.scope.RecordScope.Level.MANAGE;
import static com.sairo.be.global.security.scope.RecordScope.Level.VIEW;

import com.sairo.be.global.security.scope.RecordScope.Level;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class RecordScopeRules {

  enum Handling {
    NOT_APPLICABLE,
    FILTERED,
    RECORD,
    LINKED_RECORD,
    BLOCKED
  }

  record Rule(Handling handling, RecordSource source, Level level, Level references) {}

  private static final Map<String, Rule> RULES = rules();

  private RecordScopeRules() {}

  static Optional<Rule> find(String method, String pattern) {
    return Optional.ofNullable(RULES.get(("HEAD".equals(method) ? "GET" : method) + " " + pattern));
  }

  public static Set<String> classified() {
    return RULES.keySet();
  }

  private static Map<String, Rule> rules() {
    Map<String, Rule> rules = new HashMap<>();
    notApplicable(rules);
    customers(rules);
    properties(rules);
    home(rules);
    work(rules);
    contracts(rules);
    visits(rules);
    blocked(rules);
    return Map.copyOf(rules);
  }

  private static void notApplicable(Map<String, Rule> rules) {
    Rule open = new Rule(Handling.NOT_APPLICABLE, null, null, null);
    put(
        rules,
        open,
        "GET /api/devices",
        "POST /api/devices",
        "POST /api/devices/unregister",
        "DELETE /api/devices/{deviceId}",
        "GET /api/offices/current",
        "GET /api/offices/current/expiry-notice-policy",
        "GET /api/offices/current/memberships",
        "GET /api/offices/current/owner-transfer",
        "GET /api/offices/current/subprocessing-consent",
        "GET /api/owner-transfers/{transferId}",
        "POST /api/owner-transfers/{transferId}/accept",
        "POST /api/owner-transfers/{transferId}/reject",
        "POST /api/memberships/me/leave",
        "POST /api/addresses/search",
        "POST /api/addresses/buildings/search",
        "POST /api/addresses/buildings/register",
        "POST /api/addresses/buildings/units",
        "POST /api/addresses/buildings/unit-area",
        "GET /api/property-categories",
        "POST /api/property-categories",
        "PATCH /api/property-categories/{categoryId}",
        "GET /api/property-categories/{categoryId}/fields",
        "POST /api/property-categories/{categoryId}/fields",
        "PATCH /api/property-categories/{categoryId}/fields/{fieldDefinitionId}",
        "GET /api/view-preferences",
        "GET /api/view-preferences/{key}",
        "PUT /api/view-preferences/{key}",
        "DELETE /api/view-preferences/{key}",
        "GET /api/notifications",
        "POST /api/notifications/read-all",
        "POST /api/notifications/{notificationId}/read",
        "GET /api/visit-request-notices",
        "POST /api/visit-request-notices/read-all",
        "POST /api/visit-request-notices/{noticeId}/read",
        "GET /api/work/features",
        "GET /api/quick-records/customer-defaults",
        "GET /api/import-permissions/me",
        "GET /api/visit-trust/me",
        "GET /api/apply-grants/received");
  }

  private static void customers(Map<String, Rule> rules) {
    put(
        rules,
        filtered(null),
        "GET /api/customers",
        "POST /api/customers/search",
        "POST /api/customers/slice",
        "POST /api/customers/count",
        "POST /api/customers/filter",
        "GET /api/customers/duplicate-candidates",
        "POST /api/customers/duplicate-candidates",
        "POST /api/customers",
        "GET /api/work/customers");
    put(
        rules,
        record(RecordSource.CUSTOMER, VIEW),
        "GET /api/customers/{customerId}",
        "GET /api/customers/{customerId}/assistant-view",
        "GET /api/customers/{customerId}/consultations",
        "GET /api/customers/{customerId}/inquiries",
        "GET /api/customers/{customerId}/inquiries/{inquiryId}/history",
        "GET /api/customers/{customerId}/contact-hours",
        "GET /api/customers/{customerId}/timeline");
    put(
        rules,
        record(RecordSource.CUSTOMER, EDIT),
        "PATCH /api/customers/{customerId}",
        "POST /api/customers/{customerId}/consultations",
        "POST /api/customers/{customerId}/inquiries",
        "PATCH /api/customers/{customerId}/inquiries/{inquiryId}",
        "PUT /api/customers/{customerId}/contact-hours",
        "POST /api/customers/{customerId}/property-interests",
        "POST /api/customers/{customerId}/demand-conditions");
    put(
        rules,
        record(RecordSource.CUSTOMER, MANAGE),
        "DELETE /api/customers/{customerId}",
        "POST /api/customers/{customerId}/restore");
    put(
        rules,
        record(RecordSource.CONSULTATION, VIEW),
        "GET /api/customer-consultations/{consultationId}/revisions");
    put(
        rules,
        record(RecordSource.CONSULTATION, EDIT),
        "PATCH /api/customer-consultations/{consultationId}");
    put(
        rules,
        record(RecordSource.DEMAND_CONDITION, VIEW),
        "GET /api/demand-conditions/{conditionId}/candidate-properties");
    put(
        rules,
        record(RecordSource.DEMAND_CONDITION, EDIT),
        "PATCH /api/demand-conditions/{conditionId}",
        "DELETE /api/demand-conditions/{conditionId}",
        "POST /api/demand-conditions/{conditionId}/end",
        "POST /api/demand-conditions/{conditionId}/reopen");
    put(
        rules,
        record(RecordSource.PROPERTY_INTEREST, EDIT),
        "PATCH /api/customer-property-interests/{interestId}");
  }

  private static void properties(Map<String, Rule> rules) {
    put(
        rules,
        filtered(null),
        "GET /api/properties",
        "POST /api/properties/search",
        "POST /api/properties/slice",
        "POST /api/properties/count",
        "GET /api/properties/duplicate-check",
        "POST /api/properties/duplicate-check",
        "POST /api/properties");
    put(
        rules,
        record(RecordSource.PROPERTY, VIEW),
        "GET /api/properties/{propertyId}",
        "GET /api/properties/{propertyId}/offers",
        "GET /api/properties/{propertyId}/photos/{photoId}/thumbnail",
        "GET /api/properties/{propertyId}/access-approvals",
        "GET /api/properties/{propertyId}/access-approvals/{approvalId}/approver-property-link",
        "GET /api/properties/{propertyId}/access-approvals/{approvalId}/approver-conditions",
        "GET /api/properties/{propertyId}/access-approvals/{approvalId}/apply-grants",
        "GET /api/properties/{propertyId}/cross-office-requests",
        "GET /api/properties/{propertyId}/cross-office-schedules");
    put(
        rules,
        record(RecordSource.PROPERTY, EDIT),
        "PATCH /api/properties/{propertyId}",
        "PATCH /api/properties/{propertyId}/category",
        "PUT /api/properties/{propertyId}/cover-photo",
        "POST /api/properties/{propertyId}/photos",
        "PATCH /api/properties/{propertyId}/photos/{photoId}",
        "DELETE /api/properties/{propertyId}/photos/{photoId}",
        "POST /api/properties/{propertyId}/photos/uploads/parts/{index}",
        "POST /api/properties/{propertyId}/photos/uploads/complete",
        "POST /api/properties/{propertyId}/photos/uploads/cancel",
        "PUT /api/properties/{propertyId}/fields/{fieldDefinitionId}",
        "POST /api/properties/{propertyId}/offers",
        "PATCH /api/properties/{propertyId}/offers/{offerId}",
        "POST /api/properties/{propertyId}/owner-occupants",
        "POST /api/properties/{propertyId}/contracts",
        "POST /api/properties/{propertyId}/contracts/drafts",
        "POST /api/properties/{propertyId}/access-approvals",
        "POST /api/properties/{propertyId}/access-approvals/{approvalId}/approver-property-link",
        "POST /api/properties/{propertyId}/access-approvals/{approvalId}/approver-property-link/reissue",
        "DELETE /api/properties/{propertyId}/access-approvals/{approvalId}/approver-property-link",
        "PUT /api/properties/{propertyId}/access-approvals/{approvalId}/approver-conditions/proxy",
        "POST /api/properties/{propertyId}/access-approvals/{approvalId}/apply-grants",
        "POST /api/properties/{propertyId}/access-approvals/{approvalId}/apply-grants/{grantId}/revoke");
    put(
        rules,
        record(RecordSource.PROPERTY, MANAGE),
        "DELETE /api/properties/{propertyId}",
        "POST /api/properties/{propertyId}/restore");
    put(rules, record(RecordSource.OWNER_OCCUPANT, EDIT), "PATCH /api/owner-occupants/{linkId}");
  }

  private static void home(Map<String, Rule> rules) {
    put(
        rules,
        filtered(null),
        "GET /api/home",
        "GET /api/home/calendar",
        "GET /api/home/overview",
        "GET /api/calendar/days",
        "GET /api/calendar/items",
        "GET /api/tasks",
        "POST /api/tasks/slice",
        "GET /api/tasks/open",
        "GET /api/quick-records",
        "POST /api/quick-records/customers",
        "POST /api/quick-records/properties");
    put(rules, filtered(VIEW), "POST /api/home/recent", "POST /api/tasks");
    put(rules, record(RecordSource.TASK, EDIT), "PATCH /api/tasks/{taskId}");
    put(rules, record(RecordSource.TASK, MANAGE), "DELETE /api/tasks/{taskId}");
  }

  private static void work(Map<String, Rule> rules) {
    put(rules, filtered(null), "GET /api/work/lookup", "POST /api/work/recall");
    put(rules, filtered(MANAGE), "POST /api/work/reassign");
    put(rules, filtered(VIEW), "POST /api/tasks/open", "POST /api/tasks/shared");
    put(
        rules,
        record(RecordSource.TASK, VIEW),
        "GET /api/tasks/{taskId}",
        "POST /api/tasks/{taskId}/claim",
        "POST /api/tasks/{taskId}/take");
    put(
        rules,
        record(RecordSource.TASK, MANAGE),
        "POST /api/tasks/{taskId}/open",
        "DELETE /api/tasks/{taskId}/open",
        "POST /api/tasks/{taskId}/put-back");
    put(
        rules,
        record(RecordSource.QUICK_RECORD, EDIT),
        "POST /api/quick-records/{quickRecordId}/complete");
    put(
        rules,
        record(RecordSource.WORK_PATH, MANAGE),
        "PUT /api/work/shares/{targetType}/{targetId}");
    put(rules, record(RecordSource.WORK_QUERY, VIEW), "GET /api/work/history");
  }

  private static void contracts(Map<String, Rule> rules) {
    put(rules, filtered(null), "GET /api/contracts", "POST /api/contracts/search");
    put(
        rules,
        record(RecordSource.CONTRACT, VIEW),
        "GET /api/contracts/{contractId}",
        "GET /api/contracts/{contractId}/revisions",
        "GET /api/contracts/{contractId}/status-history",
        "GET /api/contracts/{contractId}/documents/{documentId}",
        "GET /api/contracts/{contractId}/fees",
        "GET /api/contracts/{contractId}/fees/preview",
        "GET /api/contracts/{contractId}/payment-schedules",
        "GET /api/contracts/{contractId}/followup-tasks",
        "PATCH /api/contracts/{contractId}/draft",
        "DELETE /api/contracts/{contractId}/draft",
        "POST /api/contracts/{contractId}/sign",
        "POST /api/contracts/{contractId}/corrections",
        "PATCH /api/contracts/{contractId}/status",
        "PATCH /api/contracts/{contractId}/settlement-status",
        "POST /api/contracts/{contractId}/renew",
        "POST /api/contracts/{contractId}/documents",
        "POST /api/contracts/{contractId}/document-uploads",
        "GET /api/contracts/{contractId}/document-uploads/{uploadId}",
        "DELETE /api/contracts/{contractId}/document-uploads/{uploadId}",
        "PUT /api/contracts/{contractId}/document-uploads/{uploadId}/parts/{index}",
        "POST /api/contracts/{contractId}/documents/{documentId}/revision",
        "POST /api/contracts/{contractId}/fees",
        "POST /api/contracts/{contractId}/payment-schedules");
    put(
        rules,
        record(RecordSource.CONTRACT_FEE, VIEW),
        "POST /api/contract-fees/{feeId}/revisions",
        "POST /api/contract-fees/{feeId}/transactions");
    put(
        rules,
        record(RecordSource.PAYMENT_SCHEDULE, VIEW),
        "POST /api/payment-schedules/{scheduleId}/transactions");
    put(
        rules,
        record(RecordSource.CONTRACT_FOLLOWUP, VIEW),
        "PATCH /api/contract-followup-tasks/{taskId}");
  }

  private static void visits(Map<String, Rule> rules) {
    put(rules, filtered(null), "GET /api/visit-coordinations", "GET /api/visit-reviews/received");
    put(rules, filtered(VIEW), "POST /api/visit-coordinations");
    put(rules, filtered(null), "POST /api/visit-reviews/{reviewId}/disputes");
    put(
        rules,
        record(RecordSource.VISIT, VIEW),
        "GET /api/visit-coordinations/{coordinationId}",
        "POST /api/visit-coordinations/{coordinationId}/candidate-properties",
        "DELETE /api/visit-coordinations/{coordinationId}/candidate-properties/{candidateId}",
        "POST /api/visit-coordinations/{coordinationId}/customer",
        "POST /api/visit-coordinations/{coordinationId}/customer-link",
        "POST /api/visit-coordinations/{coordinationId}/customer-link/reissue",
        "POST /api/visit-coordinations/{coordinationId}/contact-records",
        "GET /api/visit-coordinations/{coordinationId}/contact-records",
        "POST /api/visit-coordinations/{coordinationId}/reschedule",
        "POST /api/visit-coordinations/{coordinationId}/access-revocations",
        "POST /api/visit-coordinations/{coordinationId}/cancel",
        "POST /api/visit-coordinations/{coordinationId}/clone",
        "POST /api/visit-coordinations/{coordinationId}/visit-requests",
        "GET /api/visit-coordinations/{coordinationId}/visit-requests",
        "PUT /api/visit-coordinations/{coordinationId}/schedule",
        "GET /api/visit-coordinations/{coordinationId}/schedule/conflicts",
        "PATCH /api/visit-coordinations/{coordinationId}/manager",
        "GET /api/visit-coordinations/{coordinationId}/confirmation-deliveries");
    put(
        rules,
        new Rule(Handling.LINKED_RECORD, RecordSource.VISIT, VIEW, VIEW),
        "GET /api/visit-coordinations/{coordinationId}/confirmation-messages",
        "POST /api/visit-coordinations/{coordinationId}/confirmation-deliveries");
    put(
        rules,
        record(RecordSource.VISIT_REQUEST, VIEW),
        "GET /api/visit-requests/{requestId}",
        "POST /api/visit-requests/{requestId}/withdraw");
    put(
        rules,
        record(RecordSource.SCHEDULE_ITEM, VIEW),
        "PATCH /api/visit-schedule-items/{itemId}/result",
        "GET /api/visit-schedule-items/{itemId}/result-history",
        "POST /api/visit-schedule-items/{itemId}/assistant-notice",
        "GET /api/visit-schedule-items/{itemId}/assistant-notices",
        "POST /api/visit-schedule-items/{itemId}/change-requests");
    put(
        rules,
        record(RecordSource.ASSISTANT_NOTICE, VIEW),
        "POST /api/visit-assistant-notices/{noticeId}/confirm");
  }

  private static void blocked(Map<String, Rule> rules) {
    put(
        rules,
        new Rule(Handling.BLOCKED, null, null, null),
        "POST /api/field-search",
        "POST /api/property-buildings/slice",
        "POST /api/property-buildings/units",
        "GET /api/demand-conditions/{conditionId}/matching-properties",
        "GET /api/properties/{propertyId}/matching-customers",
        "GET /api/bulk-jobs",
        "POST /api/bulk-jobs",
        "POST /api/bulk-jobs/preview",
        "GET /api/bulk-jobs/{jobId}",
        "GET /api/bulk-jobs/{jobId}/items",
        "POST /api/bulk-jobs/{jobId}/cancel",
        "POST /api/bulk-jobs/{jobId}/retry",
        "POST /api/customers/count-jobs",
        "GET /api/customers/count-jobs/{jobId}",
        "DELETE /api/customers/count-jobs/{jobId}",
        "POST /api/properties/count-jobs",
        "GET /api/properties/count-jobs/{jobId}",
        "DELETE /api/properties/count-jobs/{jobId}",
        "GET /api/exports",
        "POST /api/exports",
        "GET /api/exports/allowed-tables",
        "GET /api/exports/summary",
        "GET /api/exports/{exportId}",
        "POST /api/exports/{exportId}/cancel",
        "POST /api/exports/{exportId}/retry",
        "GET /api/import-batches",
        "POST /api/import-batches",
        "GET /api/import-batches/{batchId}",
        "PUT /api/import-batches/{batchId}/sheet",
        "GET /api/import-batches/{batchId}/mapping-suggestion",
        "GET /api/import-batches/{batchId}/preservation",
        "PUT /api/import-batches/{batchId}/mapping",
        "GET /api/import-batches/{batchId}/preview",
        "POST /api/import-batches/{batchId}/execute",
        "POST /api/import-batches/{batchId}/cancel",
        "POST /api/import-batches/{batchId}/retry-failed",
        "GET /api/import-batches/{batchId}/rows",
        "PUT /api/import-batches/{batchId}/rows/{rowNumber}/correction",
        "GET /api/import-batches/{batchId}/failed-rows.csv",
        "POST /api/import-batches/google-sheets",
        "GET /api/import-batches/{batchId}/property-activation",
        "POST /api/import-batches/{batchId}/property-activation",
        "GET /api/import-batches/{batchId}/reconciliation",
        "POST /api/import-batches/{batchId}/rows/contract-end-dates",
        "POST /api/import-batches/{batchId}/stop",
        "GET /api/import-sessions",
        "POST /api/import-sessions",
        "GET /api/import-sessions/{sessionId}",
        "POST /api/import-sessions/{sessionId}/execute",
        "POST /api/import-sessions/{sessionId}/mapping",
        "POST /api/import-sessions/{sessionId}/retry-failed",
        "POST /api/import-sessions/{sessionId}/stop",
        "DELETE /api/import-sessions/{sessionId}/files/{batchId}",
        "POST /api/import-uploads",
        "GET /api/import-uploads/{uploadId}",
        "DELETE /api/import-uploads/{uploadId}",
        "POST /api/import-uploads/{uploadId}/complete",
        "PUT /api/import-uploads/{uploadId}/parts/{index}",
        "GET /api/settlements",
        "GET /api/settlements/{yearMonth}",
        "GET /api/settlements/{yearMonth}/details",
        "GET /api/settlements/{yearMonth}/export",
        "GET /api/settlements/{yearMonth}/export.xlsx",
        "GET /api/settlements/{yearMonth}/memo",
        "PUT /api/settlements/{yearMonth}/memo",
        "POST /api/entity-lifecycle-events/{eventId}/corrections");
  }

  private static Rule filtered(Level references) {
    return new Rule(Handling.FILTERED, null, null, references);
  }

  private static Rule record(RecordSource source, Level level) {
    return new Rule(Handling.RECORD, source, level, VIEW);
  }

  private static void put(Map<String, Rule> rules, Rule rule, String... routes) {
    for (String route : routes) {
      if (rules.put(route, rule) != null) {
        throw new IllegalStateException("범위 규칙이 두 번 등록됐습니다. " + route);
      }
    }
  }
}
