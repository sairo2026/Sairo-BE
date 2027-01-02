package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.global.error.FieldErrorCode;
import java.util.List;
import java.util.function.Function;

/** 같은 전체 회수 범위에서 재반입할 행과 원본 대조용 행을 분리한다. */
enum ReimportSheets {
  PROPERTY(
      "reimport-v2/property",
      "매물",
      ImportTargetType.PROPERTY,
      "회수V2매물번호,매물명,기본주소,상세주소,전용면적,공용면적,공급면적,대지면적,연면적,입주가능일,입주협의,관리비,관리비포함항목,점유상태,매물설명,매물메모,매물건물명,거래유형,매매가(원),보증금(원),월세(원),담당자"),
  CONTRACT(
      "reimport-v2/contract",
      "계약",
      ImportTargetType.CONTRACT,
      "회수V2계약번호,매물번호,거래유형,체결일,매매가(원),보증금(원),월세(원),잔금일,임대시작일,임대만기일,종료여부,실제종료일,매도인임대인,임대인연락처,임대인고객번호,매수인임차인,임차인연락처,임차인고객번호,계약메모"),
  CONTACTS("reference-v2/contacts", "소유와 점유 대조", null, "관계번호,매물번호,고객번호,역할,시작일,종료일,고객명,연락처,보조연락처"),
  SOURCE_IDS("reference-v2/source-ids", "원본 번호 대조", null, "종류,회수번호,원본출처,원본번호");

  final String path;
  final String sheet;
  final ImportTargetType type;
  final List<String> headers;

  ReimportSheets(String path, String sheet, ImportTargetType type, String headers) {
    this.path = path;
    this.sheet = sheet;
    this.type = type;
    this.headers = List.of(headers.split(","));
  }

  // 파일명과 사용자가 정한 출처명은 판별에 쓰지 않는다. 기존 V2에는 첫 열의 버전 표지가 없다.
  static boolean verify(
      ImportTargetType target, List<String> supplied, Function<String, String> mappedField) {
    for (var kind : values()) {
      var expected = kind.headers;
      boolean versioned = supplied.contains(expected.getFirst());
      if (kind.type == null) {
        if (supplied.containsAll(expected)) {
          throw ImportRequestParser.invalid(
              "file", FieldErrorCode.NOT_ALLOWED, "대조표는 일반 반입용이 아닙니다. 원본 번호와 관계를 별도로 확인해 주세요.");
        }
        continue;
      }
      String key = versioned ? expected.getFirst() : expected.getFirst().substring("회수V2".length());
      boolean hasFields = supplied.containsAll(expected.subList(1, expected.size()));
      if (!supplied.contains(key)) {
        if (hasFields) {
          throw ImportRequestParser.invalid(
              "file", FieldErrorCode.INVALID_VALUE, "회수 V2의 원본 번호 열을 확인해 주세요.");
        }
        continue;
      }
      boolean complete = supplied.size() == expected.size() && hasFields;
      if (!versioned && !complete) continue;
      if (!complete || target != kind.type) {
        throw ImportRequestParser.invalid(
            "file", FieldErrorCode.INVALID_VALUE, "회수 V2의 시트 종류와 원본 열 구성을 확인해 주세요.");
      }
      String first = expected.getFirst();
      var suggestions =
          new RuleBasedHeaderMappingSuggester()
              .suggest(ImportTargetFields.forType(kind.type), expected);
      if (suggestions.size() != expected.size()
          || suggestions.stream()
              .anyMatch(
                  item -> {
                    String source = item.sourceColumn().equals(first) ? key : item.sourceColumn();
                    return !item.targetField().equals(mappedField.apply(source));
                  })) {
        throw ImportRequestParser.invalid(
            "mappings", FieldErrorCode.INVALID_VALUE, "회수 V2의 원본 번호와 각 열을 지정된 항목에 연결해 주세요.");
      }
      return true;
    }
    if (supplied.stream()
        .anyMatch(header -> RuleBasedHeaderMappingSuggester.normalize(header).startsWith("회수v2"))) {
      throw ImportRequestParser.invalid(
          "file", FieldErrorCode.INVALID_VALUE, "회수 V2의 원본 번호 열을 확인해 주세요.");
    }
    return false;
  }

  String sql(boolean from, boolean until) {
    // 기본 CSV와 같은 기간 필터를 각 연결 대상에도 적용한다.
    String properties = ExportTables.sourceOf("property").sql(from, until);
    String customers = ExportTables.sourceOf("customer").sql(from, until);
    String contracts = ExportTables.sourceOf("contract").sql(from, until);
    return switch (this) {
      case PROPERTY ->
          """
          WITH properties AS (%s), offers AS (
            SELECT o.property_id, count(*) AS n, max(o.status) AS status,
                   max(o.deal_type) AS deal_type, max(o.sale_price) AS sale_price,
                   max(o.deposit_amount) AS deposit_amount, max(o.monthly_rent_amount) AS rent,
                   max(o.premium_amount) AS premium
              FROM property_offer o JOIN properties p ON p.id = o.property_id
             WHERE o.status IN ('AVAILABLE','NEGOTIATING') GROUP BY o.property_id
          )
          SELECT p.id, p.name, p.address, p.address_detail, p.exclusive_area_sqm,
                 p.common_area_sqm, p.supply_area_sqm, p.land_area_sqm, p.gross_floor_area_sqm,
                 p.move_in_date, p.move_in_negotiable, p.maintenance_fee_amount,
                 p.maintenance_fee_items, p.occupancy_status, p.description, p.memo,
                 p.building_name, o.deal_type, o.sale_price, o.deposit_amount, o.rent, u.name,
                 CASE WHEN p.deleted_at IS NOT NULL THEN 'excluded.archived'
                      WHEN o.n > 1 THEN 'unsupported.multipleOffers'
                      WHEN o.status = 'NEGOTIATING' THEN 'unsupported.negotiating'
                      WHEN o.premium IS NOT NULL THEN 'unsupported.premium'
                      WHEN p.managing_membership_id IS NOT NULL AND nullif(btrim(u.name),'') IS NULL
                        THEN 'unsupported.manager'
                  END AS disposition
            FROM properties p
            LEFT JOIN offers o ON o.property_id = p.id
            LEFT JOIN office_membership m ON m.id = p.managing_membership_id
                 AND m.office_id = :officeId AND m.status = 'APPROVED' AND m.role IN ('OWNER','AGENT')
            LEFT JOIN app_user u ON u.id = m.user_id AND u.account_status = 'ACTIVE'
           ORDER BY p.id
          """
              .formatted(properties);
      case CONTRACT ->
          """
          WITH contracts AS (%s), properties AS (%s), customers AS (%s), parties AS (
            SELECT a.contract_id, a.side, count(*) AS n, max(a.customer_id) AS customer_id,
                   max(a.name) AS name, max(a.phone) AS phone
              FROM contract_party a JOIN contracts c ON c.id = a.contract_id
             WHERE a.removed_at IS NULL GROUP BY a.contract_id, a.side
          ), endings AS (
            SELECT h.contract_id, max(h.effective_at AT TIME ZONE 'Asia/Seoul')::date AS ended_on
              FROM contract_status_history h JOIN contracts c ON c.id = h.contract_id
             WHERE h.track = 'CONTRACT' AND h.to_status = 'ENDED'
               AND NOT EXISTS (SELECT 1 FROM contract_status_history x WHERE x.supersedes_history_id = h.id)
             GROUP BY h.contract_id
          )
          SELECT c.id, c.property_id, c.deal_type, c.signed_date, c.sale_price, c.deposit_amount,
                 c.monthly_rent_amount, c.balance_due_date, c.lease_start_date, c.lease_end_date,
                 c.contract_status = 'ENDED',
                 CASE WHEN c.contract_status = 'ENDED' THEN e.ended_on END,
                 s.name, s.phone, s.customer_id, b.name, b.phone, b.customer_id, c.memo,
                 CASE WHEN c.contract_status NOT IN ('SIGNED','ENDED') THEN 'unsupported.status'
                      WHEN c.duplicate_excluded_at IS NOT NULL THEN 'excluded.duplicate'
                      WHEN c.previous_contract_id IS NOT NULL THEN 'unsupported.previousContract'
                      WHEN p.id IS NULL THEN 'excluded.propertyOutsideScope'
                      WHEN nullif(btrim(p.address),'') IS NULL THEN 'unsupported.propertyAddress'
                      WHEN s.n IS DISTINCT FROM 1 OR b.n IS DISTINCT FROM 1 THEN 'unsupported.partyCount'
                      WHEN (s.customer_id IS NOT NULL AND sc.id IS NULL)
                        OR (b.customer_id IS NOT NULL AND bc.id IS NULL) THEN 'excluded.customerOutsideScope'
                      WHEN c.contract_status = 'ENDED' AND e.ended_on IS NULL THEN 'unsupported.endDate'
                  END AS disposition
            FROM contracts c
            LEFT JOIN properties p ON p.id = c.property_id AND p.deleted_at IS NULL
            LEFT JOIN parties s ON s.contract_id = c.id AND s.side = 'SELLER_LANDLORD'
            LEFT JOIN parties b ON b.contract_id = c.id AND b.side = 'BUYER_TENANT'
            LEFT JOIN customers sc ON sc.id = s.customer_id AND sc.deleted_at IS NULL
            LEFT JOIN customers bc ON bc.id = b.customer_id AND bc.deleted_at IS NULL
            LEFT JOIN endings e ON e.contract_id = c.id
           ORDER BY c.id
          """
              .formatted(contracts, properties, customers);
      case CONTACTS ->
          """
          WITH properties AS (%s), customers AS (%s)
          SELECT r.id, r.property_id, r.customer_id, r.role, r.start_date, r.end_date,
                 c.name, c.phone, c.secondary_phone,
                 CASE WHEN c.id IS NULL THEN 'excluded.customerOutsideScope'
                      WHEN p.deleted_at IS NOT NULL OR c.deleted_at IS NOT NULL THEN 'excluded.archived'
                  END AS disposition
            FROM property_owner_occupant r
            JOIN properties p ON p.id = r.property_id
            LEFT JOIN customers c ON c.id = r.customer_id
           WHERE r.office_id = :officeId ORDER BY r.id
          """
              .formatted(properties, customers);
      case SOURCE_IDS ->
          """
          WITH properties AS (%s), customers AS (%s), contracts AS (%s),
          entities AS (
            SELECT 'CUSTOMER' AS kind, id FROM customers WHERE deleted_at IS NULL
            UNION ALL SELECT 'PROPERTY', id FROM properties WHERE deleted_at IS NULL
            UNION ALL SELECT 'CONTRACT', id FROM contracts
          )
          SELECT e.kind, e.id, l.source_system, l.source_id,
                 CASE WHEN l.source_id LIKE 'SAIRO-AUTO-%%' THEN 'excluded.generated' END AS disposition
            FROM entities e JOIN import_record_link l ON l.target_entity_id = e.id
             AND l.target_entity_type = e.kind AND l.source_type = e.kind
           WHERE l.office_id = :officeId ORDER BY l.id
          """
              .formatted(properties, customers, contracts);
    };
  }
}
