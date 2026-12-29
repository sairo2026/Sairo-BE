package com.sairo.be.global.security.scope;

import com.sairo.be.global.security.scope.RecordScope.Target;

enum RecordSource {
  CUSTOMER(Target.CUSTOMER, "customerId", null),
  PROPERTY(Target.PROPERTY, "propertyId", null),
  TASK(Target.TASK, "taskId", null),
  CONTRACT(Target.CONTRACT, "contractId", null),
  VISIT(Target.VISIT, "coordinationId", null),
  CONSULTATION(
      null,
      "consultationId",
      "SELECT 'CUSTOMER' AS target, customer_id AS id FROM customer_consultation WHERE id = :id"),
  DEMAND_CONDITION(
      null,
      "conditionId",
      "SELECT 'CUSTOMER' AS target, customer_id AS id FROM customer_demand_condition WHERE id ="
          + " :id"),
  PROPERTY_INTEREST(
      null,
      "interestId",
      "SELECT 'CUSTOMER' AS target, customer_id AS id FROM customer_property_interest WHERE id ="
          + " :id"),
  OWNER_OCCUPANT(
      null,
      "linkId",
      "SELECT 'PROPERTY' AS target, property_id AS id FROM property_owner_occupant WHERE id = :id"),
  CONTRACT_FEE(
      null,
      "feeId",
      "SELECT 'CONTRACT' AS target, contract_id AS id FROM contract_fee WHERE id = :id"),
  PAYMENT_SCHEDULE(
      null,
      "scheduleId",
      "SELECT 'CONTRACT' AS target, contract_id AS id FROM contract_payment_schedule WHERE id ="
          + " :id"),
  CONTRACT_FOLLOWUP(
      null,
      "taskId",
      "SELECT 'CONTRACT' AS target, contract_id AS id FROM contract_followup_task WHERE id = :id"),
  VISIT_REQUEST(
      null,
      "requestId",
      "SELECT 'VISIT' AS target, coordination_id AS id FROM visit_request WHERE id = :id"),
  SCHEDULE_ITEM(
      null,
      "itemId",
      "SELECT 'VISIT' AS target, coordination_id AS id FROM visit_schedule_item WHERE id = :id"),
  ASSISTANT_NOTICE(
      null,
      "noticeId",
      "SELECT 'VISIT' AS target, si.coordination_id AS id FROM visit_assistant_notice_log n JOIN"
          + " visit_schedule_item si ON si.id = n.schedule_item_id WHERE n.id = :id"),
  QUICK_RECORD(
      null,
      "quickRecordId",
      "SELECT CASE WHEN customer_id IS NULL THEN 'PROPERTY' ELSE 'CUSTOMER' END AS target,"
          + " coalesce(customer_id, property_id) AS id FROM quick_record WHERE id = :id"),
  WORK_PATH(null, null, null),
  WORK_QUERY(null, null, null);

  private final Target target;
  private final String variable;
  private final String parentSql;

  RecordSource(Target target, String variable, String parentSql) {
    this.target = target;
    this.variable = variable;
    this.parentSql = parentSql;
  }

  Target target() {
    return target;
  }

  String variable() {
    return variable;
  }

  String parentSql() {
    return parentSql;
  }
}
