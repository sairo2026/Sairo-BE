package com.sairo.be.domain.migration.controller;

import static com.sairo.be.domain.migration.ImportWorkbookFixture.filled;
import static com.sairo.be.domain.migration.ImportWorkbookFixture.template;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.export.standard-workbooks-enabled=true",
      "sairo.migration.new-fields-enabled=true",
      "sairo.migration.relation-recovery-enabled=true"
    })
class StandardReimportIntegrationTest extends ExportIntegrationTestBase {

  private Map<String, byte[]> fullExport(Cookie cookie) throws Exception {
    long id = createExport(cookie, "{\"scope\":\"FULL\"}");
    assertThat(exportStatus(id)).isEqualTo("COMPLETED");
    assertThat(exportKey(id)).isNotBlank();
    return unzipExport(id);
  }

  private JsonNode bringBack(Cookie cookie, byte[] book, String type, String sheet, int columns)
      throws Exception {
    return detail(cookie, bringBackBatch(cookie, book, type, sheet, columns)).get("counts");
  }

  private long bringBackBatch(Cookie cookie, byte[] book, String type, String sheet, int columns)
      throws Exception {
    long id = mapBatch(cookie, book, type, sheet, columns);
    mockMvc
        .perform(authedGet("/api/import-batches/" + id + "/preview", cookie))
        .andExpect(status().isOk());
    executeBatch(cookie, id);
    return id;
  }

  private long mapBatch(Cookie cookie, byte[] book, String type, String sheet, int columns)
      throws Exception {
    return mapUploaded(cookie, uploadBatch(cookie, "standard.xlsx", book, type), sheet, columns);
  }

  private long mapUploaded(Cookie cookie, long id, String sheet, int columns) throws Exception {
    String path = "/api/import-batches/" + id;
    assertThat(detail(cookie, id).get("selectedSheetName").asString()).isEqualTo(sheet);
    var suggestion =
        body(
            mockMvc
                .perform(authedGet(path + "/mapping-suggestion", cookie))
                .andExpect(status().isOk()));
    var selected = JsonNodeFactory.instance.objectNode().put("sourceSystem", "SAIRO");
    var mappings = selected.putArray("mappings");
    for (var match : suggestion.get("suggestedMappings")) {
      mappings
          .addObject()
          .put("sourceColumn", match.get("sourceColumn").asString())
          .put("targetField", match.get("targetField").asString());
    }
    assertThat(mappings.size()).isEqualTo(columns);
    confirmMapping(cookie, id, selected.toString());
    return id;
  }

  private void assertManagerSummary(Cookie cookie, byte[] properties, boolean expected)
      throws Exception {
    byte[] mixed;
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(properties));
        var output = new ByteArrayOutputStream()) {
      var sheet = book.getSheet("매물");
      // Only the original record on the second page needs a recovery manager.
      sheet.shiftRows(1, 1, 25);
      for (int i = 1; i <= 25; i++) {
        var other = sheet.createRow(i);
        other.createCell(0).setCellValue(Integer.toString(800_000 + i));
        other.createCell(1).setCellValue("담당자 정보 없는 별도 매물 " + i);
      }
      book.write(output);
      mixed = output.toByteArray();
    }
    long id = mapBatch(cookie, mixed, "PROPERTY", "매물", 22);
    String url = "/api/import-batches/" + id + "/preview?size=25&page=";
    for (int page : List.of(0, 1)) {
      var preview = body(mockMvc.perform(authedGet(url + page, cookie)).andExpect(status().isOk()));
      assertThat(preview.get("rows").size()).isEqualTo(page == 0 ? 25 : 1);
      var summary = preview.get("summary");
      assertThat(summary.get("rowCount").asInt()).isEqualTo(26);
      assertThat(summary.get("errorRowCount").asInt()).isZero();
      assertThat(summary.get("newCount").asInt()).isEqualTo(expected ? 26 : 25);
      assertThat(summary.get("recoveryManagerRequired").asBoolean()).isEqualTo(expected);
    }
  }

  private void retry(Cookie cookie, long id, String query) throws Exception {
    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + id + "/retry-failed" + query, "", cookie))
        .andExpect(status().isOk());
    assertThat(detail(cookie, id).get("counts").get("succeeded").asInt()).isOne();
  }

  private void assertUnresolved(Cookie cookie, long id, String reason) throws Exception {
    assertThat(detail(cookie, id).get("counts").get("failed").asInt()).isOne();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM import_row_result WHERE batch_id = ? AND result ="
                    + " 'FAILED'",
                String.class,
                id))
        .contains(reason);
  }

  @ParameterizedTest
  @ValueSource(strings = {"simple", "standard"})
  void 두_양식에서_단독_시트별로_저장하고_같은_자료는_건너뛴다(String variant) throws Exception {
    var target = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(target);
    boolean simple = variant.equals("simple");
    List<Object> customer =
        simple
            ? List.of("0008", "합성고객", "01000000000", "", "", "합성메모")
            : List.of("0008", "합성고객", "아니오", "01000000000", "", "", "합성메모");
    byte[] customers = filled(variant, List.of(customer), List.of());
    byte[] properties =
        filled(
            variant,
            List.of(),
            List.of(List.of("0008", "합성매물", "", "", 32.5, "", "", "", "", "", "아니오", 0)));
    for (String outcome : List.of("succeeded", "skippedDuplicate")) {
      assertThat(
              bringBack(cookie, customers, "CUSTOMER", "고객", customer.size()).get(outcome).asInt())
          .isOne();
      assertThat(bringBack(cookie, properties, "PROPERTY", "매물", 16).get(outcome).asInt()).isOne();
    }
    long office = target.office().getId();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id=? AND NOT is_corporation AND"
                    + " phone='010-0000-0000' AND memo='합성메모'",
                Long.class,
                office))
        .isOne();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id=? AND exclusive_area_sqm=32.5 AND"
                    + " maintenance_fee_amount=0",
                Long.class,
                office))
        .isOne();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT source_type FROM import_record_link WHERE office_id=? AND source_id='0008'",
                String.class,
                office))
        .containsExactlyInAnyOrder("CUSTOMER", "PROPERTY");
  }

  @Test
  void 기존_법인에_공란이나_법인열_없는_양식을_다시_가져와도_기존값을_보존한다() throws Exception {
    var target = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(target);
    var original =
        filled("standard", List.of(List.of("001", "합성법인", "예", "01000000000")), List.of());
    var blank = filled("standard", List.of(List.of("001", "합성법인", " ")), List.of());
    var simple = filled("simple", List.of(List.of("002", "합성법인", "01000000000")), List.of());
    assertThat(bringBack(cookie, original, "CUSTOMER", "고객", 7).get("succeeded").asInt()).isOne();
    assertThat(
            bringBack(cookie, blank, "CUSTOMER", "고객", 7)
                .get("skippedByReason")
                .get("alreadyImported")
                .asInt())
        .isOne();
    assertThat(
            bringBack(cookie, simple, "CUSTOMER", "고객", 6)
                .get("skippedByReason")
                .get("duplicateExisting")
                .asInt())
        .isOne();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT is_corporation FROM customer WHERE office_id=?",
                Boolean.class,
                target.office().getId()))
        .containsExactly(true);
  }

  @Test
  void 빈_양식은_저장하지_않고_이름이_빠진_행은_실패로_집계한다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(uploadRequest(cookie, "blank.xlsx", template("simple"), "CUSTOMER"))
        .andExpect(status().isBadRequest());
    assertThat(count("import_batch")).isZero();
    var unnamed = filled("simple", List.of(List.of("01", " ")), List.of(List.of("02", " ")));
    assertThat(bringBack(cookie, unnamed, "CUSTOMER", "고객", 6).get("failed").asInt()).isOne();
    assertThat(bringBack(cookie, unnamed, "PROPERTY", "매물", 16).get("failed").asInt()).isOne();
    assertThat(count("import_record_link")).isZero();
  }

  @Test
  void extendedOffersPreserveAllDealCodesAndDistinguishZeroFromMissingOnRetry() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var target = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    var receiver = cookieOf(target);
    jdbcTemplate.update(
        "UPDATE app_user SET name = '합성담당' WHERE id IN (?, ?)",
        owner.principal().userId(),
        target.principal().userId());
    for (String deal : List.of("SALE", "JEONSE", "MONTHLY")) {
      long id = createProperty(cookie, "합성매물" + deal, categoryIdOf("APARTMENT"));
      jdbcTemplate.update(
          "UPDATE property SET address = name, managing_membership_id = ? WHERE id = ?",
          owner.membership().getId(),
          id);
      switch (deal) {
        case "SALE" -> insertOffer(id, deal, "AVAILABLE", 2000000L, null, null);
        case "JEONSE" -> insertOffer(id, deal, "AVAILABLE", null, 1500000L, null);
        case "MONTHLY" -> insertOffer(id, deal, "AVAILABLE", null, 0L, 990000L);
        default -> throw new AssertionError(deal);
      }
    }
    grantStepUp(cookie);
    var files = fullExport(cookie);
    byte[] book = files.get("reimport-v2/property-1.xlsx");
    var original = SpreadsheetParser.parse(book, "p.xlsx", "매물").find("매물").orElseThrow();
    assertThat(original.rows())
        .extracting(row -> row.cell(17))
        .containsExactlyInAnyOrder("SALE", "JEONSE", "MONTHLY");
    long batch = bringBackBatch(receiver, book, "PROPERTY", "매물", 22);
    var initial = detail(receiver, batch).get("counts");
    assertThat(initial.get("failed").asInt()).isEqualTo(3);
    assertThat(initial.get("succeeded").asInt()).isZero();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT failure_reason FROM import_row_result WHERE batch_id = ? AND result ="
                    + " 'FAILED'",
                String.class,
                batch))
        .hasSize(3)
        .allSatisfy(reason -> assertThat(reason).contains("RECOVERY_MANAGER_REQUIRED"));

    String url = "/api/import-batches/" + batch + "/failed-rows.csv?retry=true";
    byte[] csv =
        mockMvc
            .perform(authedGet(url, receiver))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    var retry = SpreadsheetParser.parse(csv, "retry.csv", "Sheet1").find("Sheet1").orElseThrow();
    assertThat(retry.headers()).isEqualTo(original.headers());
    assertThat(retry.rows()).isEqualTo(original.rows());
    long reuploaded =
        mapUploaded(receiver, uploadBatch(receiver, "retry.csv", csv, "PROPERTY"), "Sheet1", 22);
    var preview =
        body(
            mockMvc
                .perform(authedGet("/api/import-batches/" + reuploaded + "/preview", receiver))
                .andExpect(status().isOk()));
    assertThat(preview.get("summary").get("recoveryManagerRequired").asBoolean()).isTrue();
    executeBatch(receiver, reuploaded);
    assertThat(detail(receiver, reuploaded).get("counts").get("failed").asInt()).isEqualTo(3);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id = ?",
                Long.class,
                target.office().getId()))
        .isZero();

    long manager = target.membership().getId();
    mockMvc
        .perform(
            jsonPostAs(
                "/api/import-batches/" + batch + "/retry-failed?managingMembershipId=" + manager,
                "",
                receiver))
        .andExpect(status().isOk());
    for (String result : List.of("succeeded", "skippedDuplicate")) {
      var counts =
          result.equals("succeeded")
              ? detail(receiver, batch).get("counts")
              : bringBack(receiver, book, "PROPERTY", "매물", 22);
      assertThat(counts.get(result).asInt()).isEqualTo(3);
      assertThat(counts.get("failed").asInt()).isZero();
      assertThat(
              jdbcTemplate.queryForList(
                  "SELECT managing_membership_id FROM property WHERE office_id = ?",
                  Long.class,
                  target.office().getId()))
          .containsExactly(manager, manager, manager);
      assertThat(
              jdbcTemplate.queryForList(
                  """
                  SELECT concat_ws('/', o.deal_type, coalesce(o.sale_price::text, '-'),
                                   coalesce(o.deposit_amount::text, '-'), coalesce(o.monthly_rent_amount::text, '-'))
                    FROM property p JOIN property_offer o ON p.id = o.property_id
                   WHERE p.office_id = ?
                  """,
                  String.class,
                  target.office().getId()))
          .containsExactlyInAnyOrder(
              "SALE/2000000/-/-", "JEONSE/-/1500000/-", "MONTHLY/-/0/990000");
    }
  }

  @Test
  void 확장_매물과_계약은_같은_출처의_고객과_연결하고_대조표에_다른_사무소를_섞지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var target = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    var receiver = cookieOf(target);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    jdbcTemplate.update(
        "UPDATE app_user SET name = '합성담당' WHERE id IN (?, ?)",
        owner.principal().userId(),
        target.principal().userId());
    executeBatch(cookie, readyCustomerBatch(cookie, "0008,합성임대,01000000000,,"));
    long seller =
        jdbcTemplate.queryForObject(
            "SELECT id FROM customer WHERE office_id = ?", Long.class, office);
    long buyer = insertCustomer(office, manager, "합성임차");
    long property = createProperty(cookie, "합성매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET address = name, building_name = '합성건물', managing_membership_id = ?"
            + " WHERE id = ?",
        manager,
        property);
    insertOffer(property, "MONTHLY", "AVAILABLE", null, 0L, 990000L);
    jdbcTemplate.update(
        "INSERT INTO property_owner_occupant"
            + " (office_id, property_id, customer_id, role, start_date)"
            + " VALUES (?, ?, ?, 'OWNER', current_date - 5),"
            + " (?, ?, ?, 'OCCUPANT', current_date - 3)",
        office,
        property,
        seller,
        office,
        property,
        buyer);
    long contract =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO contract
              (office_id, property_id, deal_type, managing_membership_id, contract_status,
               seller_landlord_name, buyer_tenant_name, signed_date, balance_due_date,
               lease_start_date, lease_end_date, deposit_amount, monthly_rent_amount)
            VALUES (?, ?, 'MONTHLY', ?, 'SIGNED', '합성임대', '합성임차', current_date - 5,
                    current_date - 3, current_date - 3, current_date + 360, 1000000, 990000)
            RETURNING id
            """,
            Long.class,
            office,
            property,
            manager);
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name, customer_id)"
            + " VALUES (?, 'SELLER_LANDLORD', 1, '합성임대', ?),"
            + " (?, 'BUYER_TENANT', 1, '합성임차', ?)",
        contract,
        seller,
        contract,
        buyer);
    long multi = createProperty(cookie, "복수조건", categoryIdOf("APARTMENT"));
    insertOffer(multi, "SALE", "AVAILABLE", 2000000L, null, null);
    insertOffer(multi, "JEONSE", "AVAILABLE", null, 1500000L, null);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var otherCookie = cookieOf(other);
    executeBatch(otherCookie, readyCustomerBatch(otherCookie, "0009,다른합성,,,"));
    createProperty(otherCookie, "다른합성매물", categoryIdOf("APARTMENT"));

    grantStepUp(cookie);
    var files = fullExport(cookie);
    assertThat(files)
        .containsKeys(
            "reimport-v2/property-1.xlsx",
            "reimport-v2/contract-1.xlsx",
            "reference-v2/contacts-1.xlsx",
            "reference-v2/source-ids-1.xlsx");
    byte[] properties = files.get("reimport-v2/property-1.xlsx");
    byte[] contracts = files.get("reimport-v2/contract-1.xlsx");
    var contacts =
        SpreadsheetParser.parse(files.get("reference-v2/contacts-1.xlsx"), "c.xlsx", "소유와 점유 대조")
            .find("소유와 점유 대조")
            .orElseThrow()
            .rows();
    assertThat(contacts).hasSize(2);
    assertThat(contacts.getFirst().cell(7)).isEqualTo("010-0000-0000");
    assertThat(contacts.getLast().cell(3)).isEqualTo("OCCUPANT");
    var ids =
        SpreadsheetParser.parse(files.get("reference-v2/source-ids-1.xlsx"), "i.xlsx", "원본 번호 대조")
            .find("원본 번호 대조")
            .orElseThrow()
            .rows();
    assertThat(ids).hasSize(1);
    assertThat(ids.getFirst().cell(3)).isEqualTo("0008");
    assertThat(new String(files.get("manifest.json"), StandardCharsets.UTF_8))
        .contains("workbooksV2", "unsupported.multipleOffers");
    var v2 = JsonMapper.builder().build().readTree(files.get("manifest.json")).get("workbooksV2");
    var restore = v2.get("relationRestore");
    assertThat(restore.get("automatic").asBoolean()).isFalse();
    assertThat(restore.get("requiresOwner").asBoolean()).isTrue();
    assertThat(restore.get("ownerRows").asInt()).isOne();
    assertThat(restore.get("occupantRows").asInt()).isOne();
    assertThat(restore.get("manualReviewRows").asInt()).isEqualTo(2);
    assertThat(restore.get("notRestoredByImport").asInt()).isEqualTo(2);
    assertThat(restore.get("unavailableRows").asInt()).isZero();
    assertThat(v2.get("counts").get("PROPERTY").get("notWritten").asInt()).isOne();
    assertManagerSummary(receiver, properties, true);
    long propertyBatch = bringBackBatch(receiver, properties, "PROPERTY", "매물", 22);
    assertUnresolved(receiver, propertyBatch, "RECOVERY_MANAGER_REQUIRED");
    retry(receiver, propertyBatch, "?managingMembershipId=" + target.membership().getId());
    assertManagerSummary(receiver, properties, false);
    long contractBatch = bringBackBatch(receiver, contracts, "CONTRACT", "계약", 19);
    assertUnresolved(receiver, contractBatch, "CUSTOMER_SOURCE_UNRESOLVED");
    byte[] customers = files.get("reimport/SAIRO-1.xlsx");
    assertThat(bringBack(receiver, customers, "CUSTOMER", "고객", 7).get("succeeded").asInt())
        .isEqualTo(2);
    retry(receiver, contractBatch, "");
    assertThat(bringBack(receiver, customers, "CUSTOMER", "고객", 7).get("skippedDuplicate").asInt())
        .isEqualTo(2);
    assertThat(
            bringBack(receiver, properties, "PROPERTY", "매물", 22).get("skippedDuplicate").asInt())
        .isOne();
    assertThat(bringBack(receiver, contracts, "CONTRACT", "계약", 19).get("skippedDuplicate").asInt())
        .isOne();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property_owner_occupant WHERE office_id = ?",
                Long.class,
                target.office().getId()))
        .isZero();
    for (var contact : contacts) {
      var row =
          JsonNodeFactory.instance
              .objectNode()
              .put("sourceSystem", "SAIRO")
              .put("relationSourceId", contact.cell(0))
              .put("propertySourceId", contact.cell(1))
              .put("customerSourceId", contact.cell(2))
              .put("role", contact.cell(3))
              .put("startDate", contact.cell(4));
      var preview =
          body(
              mockMvc
                  .perform(
                      jsonPostAs(restore.get("previewPath").asString(), row.toString(), receiver))
                  .andExpect(status().isOk()));
      assertThat(preview.get("status").asString()).isEqualTo("READY");
      var confirmation =
          JsonNodeFactory.instance
              .objectNode()
              .put("confirm", true)
              .put("previewToken", preview.get("previewToken").asString());
      confirmation.set("relation", row);
      var saved =
          body(
              mockMvc
                  .perform(
                      jsonPostAs(
                              restore.get("confirmPath").asString(),
                              confirmation.toString(),
                              receiver)
                          .header("If-Match", preview.get("customerVersion").longValue()))
                  .andExpect(status().isOk()));
      assertThat(saved.get("status").asString()).isEqualTo("RESTORED");
    }
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM property_owner_occupant r
                JOIN import_record_link c ON c.office_id = r.office_id AND c.target_entity_id = r.customer_id
                  AND c.source_system = 'SAIRO' AND c.target_entity_type = 'CUSTOMER'
                WHERE r.office_id = ? AND r.confirmed_by_membership_id = ? AND r.confirmed_at IS NOT NULL
                  AND ((r.role = 'OWNER' AND c.source_id = ? AND r.start_date = current_date - 5)
                    OR (r.role = 'OCCUPANT' AND c.source_id = ? AND r.start_date = current_date - 3))
                """,
                Long.class,
                target.office().getId(),
                target.membership().getId(),
                Long.toString(seller),
                Long.toString(buyer)))
        .isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM contract c
                JOIN property p ON p.id = c.property_id AND p.office_id = c.office_id
                JOIN property_offer o ON o.property_id = p.id
                JOIN contract_party a ON a.contract_id = c.id
                JOIN customer u ON u.id = a.customer_id AND u.office_id = c.office_id
                WHERE c.office_id = ? AND c.lease_end_date = current_date + 360
                  AND p.building_name = '합성건물' AND p.managing_membership_id = ?
                  AND o.deposit_amount = 0 AND o.monthly_rent_amount = 990000 AND u.name = a.name
                """,
                Long.class,
                target.office().getId(),
                target.membership().getId()))
        .isEqualTo(2L);
    assertThat(unzipExport(createExport(cookie, tablesBody("PROPERTY"))))
        .doesNotContainKeys("reimport-v2/property-1.xlsx", "reference-v2/contacts-1.xlsx");
  }

  @Test
  void 전체_회수의_두_시트를_빈_사무소로_가져오고_같은_자료를_재실행해도_한_건씩이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long id = insertCustomer(owner.office().getId(), owner.membership().getId(), "합성고객");
    insertCustomer(other.office().getId(), other.membership().getId(), "타사합성");
    jdbcTemplate.update("UPDATE customer SET phone='010-0000-0000',memo='=2+3' WHERE id=?", id);
    long property = createProperty(cookie, "합성매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET common_area_sqm=NULL,maintenance_fee_amount=120000 WHERE id=?",
        property);
    grantStepUp(cookie);
    var files = fullExport(cookie);
    assertThat(files)
        .doesNotContainKeys(
            "reimport-v2/contract-1.xlsx",
            "reference-v2/contacts-1.xlsx",
            "reference-v2/source-ids-1.xlsx");
    String path = "reimport/SAIRO-1.xlsx";
    assertThat(files).containsKeys(path, "data/customer.csv", "data/property.csv", "manifest.json");
    assertThat(new String(files.get("manifest.json"), StandardCharsets.UTF_8))
        .contains("standardWorkbooks", "customer.written", "property.written", path);
    byte[] book = files.get(path);
    var parsed = SpreadsheetParser.parse(book, "standard.xlsx", "고객");
    assertThat(parsed.sheets()).hasSize(2);
    var customers = parsed.find("고객").orElseThrow().rows();
    assertThat(customers).hasSize(1);
    assertThat(customers.getFirst().cell(3)).isEqualTo("010-0000-0000");
    assertThat(customers.getFirst().cell(6)).isEqualTo("=2+3");
    var target = newStaff(OfficeMembershipRole.OWNER);
    var receiver = cookieOf(target);
    for (int run = 0; run < 2; run++) {
      var customerCounts = bringBack(receiver, book, "CUSTOMER", "고객", 7);
      var propertyCounts = bringBack(receiver, book, "PROPERTY", "매물", 16);
      String field = run == 0 ? "succeeded" : "skippedDuplicate";
      assertThat(customerCounts.get(field).asInt()).isOne();
      assertThat(propertyCounts.get(field).asInt()).isOne();
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id=? AND memo='=2+3'",
                Long.class,
                target.office().getId()))
        .isOne();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id=? AND common_area_sqm IS NULL AND"
                    + " maintenance_fee_amount=120000",
                Long.class,
                target.office().getId()))
        .isOne();
    assertThat(unzipExport(createExport(cookie, tablesBody("CUSTOMER")))).doesNotContainKey(path);
  }
}
