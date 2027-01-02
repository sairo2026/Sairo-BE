package com.sairo.be.domain.migration.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Component
public class ImportRecordBodyBuilder {

  public static final String DATA_SOURCE = "IMPORT";
  public static final String PROCESSING_BASIS = "LEGITIMATE_INTEREST";
  public static final String DATA_PURPOSE = "기존 업무 자료를 사이로로 이전";
  public static final int RETENTION_YEARS = 3;
  private static final String NO_BALANCE_DATE = "가져온 자료에 잔금 예정일이 없습니다.";

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private final JdbcClient jdbc;

  public ImportRecordBodyBuilder(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private Long customerManager(StaffPrincipal principal) {
    if (principal.role() != StaffRole.DEPUTY) {
      return principal.membershipId();
    }
    var owners =
        jdbc.sql(
                """
                SELECT m.id FROM office_membership m JOIN app_user u ON u.id = m.user_id
                WHERE m.office_id = :office AND m.status = 'APPROVED' AND m.role = 'OWNER'
                  AND u.account_status = 'ACTIVE'
                ORDER BY m.id LIMIT 2
                """)
            .param("office", principal.officeId())
            .query(Long.class)
            .list();
    if (owners.size() != 1) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return owners.get(0);
  }

  public ObjectNode customer(
      StaffPrincipal principal, Map<String, Object> values, LocalDate retentionUntil) {
    ObjectNode body = MAPPER.createObjectNode();
    body.put(
        "isCorporation",
        Boolean.TRUE.equals(values.get(ImportTargetFields.CUSTOMER_IS_CORPORATION)));
    body.put("name", (String) values.get(ImportTargetFields.CUSTOMER_NAME));
    body.put("managingMembershipId", customerManager(principal));
    body.put("dataSource", DATA_SOURCE);
    body.put("processingBasis", PROCESSING_BASIS);
    body.put("dataPurpose", DATA_PURPOSE);
    body.put("retentionUntil", retentionUntil.toString());
    putText(body, "phone", values.get(ImportTargetFields.CUSTOMER_PHONE));
    putText(body, "secondaryPhone", values.get(ImportTargetFields.CUSTOMER_SECONDARY_PHONE));
    putText(body, "email", values.get(ImportTargetFields.CUSTOMER_EMAIL));
    putText(body, "memo", values.get(ImportTargetFields.CUSTOMER_MEMO));
    return body;
  }

  public ObjectNode property(Map<String, Object> values, Long managingMembershipId) {
    ObjectNode body = MAPPER.createObjectNode();
    body.put("name", (String) values.get(ImportTargetFields.PROPERTY_NAME));
    if (managingMembershipId != null) {
      body.put("managingMembershipId", managingMembershipId);
    }
    putText(body, "address", values.get(ImportTargetFields.PROPERTY_ADDRESS));
    putText(body, "addressDetail", values.get(ImportTargetFields.PROPERTY_ADDRESS_DETAIL));
    putText(body, "buildingName", values.get(ImportTargetFields.PROPERTY_BUILDING_NAME));
    putArea(body, "exclusiveAreaSqm", values.get(ImportTargetFields.EXCLUSIVE_AREA));
    putArea(body, "commonAreaSqm", values.get(ImportTargetFields.COMMON_AREA));
    putArea(body, "supplyAreaSqm", values.get(ImportTargetFields.SUPPLY_AREA));
    putArea(body, "landAreaSqm", values.get(ImportTargetFields.LAND_AREA));
    putArea(body, "grossFloorAreaSqm", values.get(ImportTargetFields.GROSS_FLOOR_AREA));
    Object moveInDate = values.get(ImportTargetFields.MOVE_IN_DATE);
    if (moveInDate != null) {
      body.put("moveInDate", moveInDate.toString());
    }
    Object negotiable = values.get(ImportTargetFields.MOVE_IN_NEGOTIABLE);
    if (negotiable instanceof Boolean flag) {
      body.put("moveInNegotiable", flag);
    }
    Object fee = values.get(ImportTargetFields.MAINTENANCE_FEE_AMOUNT);
    if (fee instanceof Number amount) {
      body.put("maintenanceFeeAmount", amount.longValue());
    }
    putText(body, "maintenanceFeeItems", values.get(ImportTargetFields.MAINTENANCE_FEE_ITEMS));
    putText(body, "occupancyStatus", values.get(ImportTargetFields.OCCUPANCY_STATUS));
    putText(body, "description", values.get(ImportTargetFields.PROPERTY_DESCRIPTION));
    putText(body, "memo", values.get(ImportTargetFields.PROPERTY_MEMO));
    return body;
  }

  public ObjectNode contract(
      StaffPrincipal principal,
      Map<String, Object> values,
      ContractImportLink link,
      Long managingMembershipId) {
    ObjectNode body = MAPPER.createObjectNode();
    body.put(
        "managingMembershipId",
        managingMembershipId == null ? customerManager(principal) : managingMembershipId);
    putText(body, "dealType", values.get(ImportTargetFields.CONTRACT_DEAL_TYPE));
    putAmount(body, "salePrice", values.get(ImportTargetFields.CONTRACT_SALE_PRICE));
    putAmount(body, "depositAmount", values.get(ImportTargetFields.CONTRACT_DEPOSIT));
    putAmount(body, "monthlyRentAmount", values.get(ImportTargetFields.CONTRACT_MONTHLY_RENT));
    putDate(body, "signedDate", values.get(ImportTargetFields.CONTRACT_SIGNED_DATE));
    putDate(body, "leaseStartDate", values.get(ImportTargetFields.CONTRACT_LEASE_START));
    putDate(body, "leaseEndDate", values.get(ImportTargetFields.CONTRACT_LEASE_END));
    Object balance = values.get(ImportTargetFields.CONTRACT_BALANCE_DUE_DATE);
    putDate(body, "balanceDueDate", balance);
    if (balance == null) {
      body.put("balanceDueDatePendingReason", NO_BALANCE_DATE);
    }
    putText(body, "memo", values.get(ImportTargetFields.CONTRACT_MEMO));
    putParty(
        body,
        "sellerLandlordParties",
        values.get(ImportTargetFields.CONTRACT_SELLER_NAME),
        values.get(ImportTargetFields.CONTRACT_SELLER_PHONE),
        link.sellerCustomerId());
    putParty(
        body,
        "buyerTenantParties",
        values.get(ImportTargetFields.CONTRACT_BUYER_NAME),
        values.get(ImportTargetFields.CONTRACT_BUYER_PHONE),
        link.buyerCustomerId());
    return body;
  }

  private static void putParty(
      ObjectNode body, String key, Object name, Object phone, Long customerId) {
    ObjectNode party = body.putArray(key).addObject();
    putText(party, "name", name);
    putText(party, "phone", phone);
    if (customerId != null) {
      party.put("customerId", customerId);
    }
  }

  private static void putAmount(ObjectNode body, String key, Object value) {
    if (value instanceof Number amount) {
      body.put(key, amount.longValue());
    }
  }

  private static void putDate(ObjectNode body, String key, Object value) {
    if (value != null) {
      body.put(key, value.toString());
    }
  }

  private static void putText(ObjectNode body, String key, Object value) {
    if (value instanceof String text && !text.isBlank()) {
      body.put(key, text);
    }
  }

  private static void putArea(ObjectNode body, String key, Object value) {
    if (value instanceof BigDecimal area) {
      body.put(key, area);
    }
  }
}
