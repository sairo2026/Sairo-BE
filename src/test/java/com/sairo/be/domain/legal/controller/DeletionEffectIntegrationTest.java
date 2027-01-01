package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(properties = "sairo.work.assigned-edit-only=true")
class DeletionEffectIntegrationTest extends CustomerIntegrationTestBase {

  private ResultActions property(Cookie cookie, long id) throws Exception {
    return mockMvc.perform(authedGet("/api/deletion-effects/properties/" + id, cookie));
  }

  private ResultActions customer(Cookie cookie, long id) throws Exception {
    return mockMvc.perform(authedGet("/api/deletion-effects/customers/" + id, cookie));
  }

  private long rows(String table, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE id = ?", Long.class, id);
  }

  @Test
  void 연결이_없으면_영구_삭제라고_답하고_실제로_지워진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long draft = createProperty(cookie, "임시", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookie, "고객", null, owner.membership().getId());

    property(cookie, draft)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("DELETE"))
        .andExpect(jsonPath("$.restorable").value(false))
        .andExpect(jsonPath("$.links.length()").value(0));
    customer(cookie, person)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("DELETE"))
        .andExpect(jsonPath("$.restorable").value(false));

    mockMvc.perform(deleteAs("/api/properties/" + draft, cookie)).andExpect(status().isNoContent());
    mockMvc.perform(deleteAs("/api/customers/" + person, cookie)).andExpect(status().isNoContent());
    assertThat(rows("property", draft)).isZero();
    assertThat(rows("customer", person)).isZero();
    assertError(property(cookie, draft), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(customer(cookie, person), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 연결이_있으면_보관이라고_답하고_종류별_건수를_주며_복원까지_이어진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long draft = createProperty(cookie, "연결", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookie, "소유자", null, owner.membership().getId());
    linkOwnerOccupant(owner.office().getId(), draft, person, "OWNER", "2024-01-01");

    property(cookie, draft)
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.restorable").value(true))
        .andExpect(jsonPath("$.links.length()").value(1))
        .andExpect(jsonPath("$.links[0].type").value("OWNER_OCCUPANT"))
        .andExpect(jsonPath("$.links[0].count").value(1))
        .andExpect(jsonPath("$.links[0].more").value(false));
    customer(cookie, person)
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.links[0].type").value("OWNER_OCCUPANT"));

    mockMvc.perform(deleteAs("/api/properties/" + draft, cookie)).andExpect(status().isNoContent());
    mockMvc.perform(deleteAs("/api/customers/" + person, cookie)).andExpect(status().isNoContent());
    property(cookie, draft).andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"));
    customer(cookie, person)
        .andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"))
        .andExpect(jsonPath("$.restorable").value(true));

    mockMvc
        .perform(jsonPostAs("/api/customers/" + person + "/restore", "{}", cookie))
        .andExpect(status().isOk());
    customer(cookie, person).andExpect(jsonPath("$.effect").value("ARCHIVE"));
  }

  @Test
  void 할_일이나_방문_연락_기록이_연결된_임시_매물은_보관이라고_답하고_실제로_보관된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long withTask = createProperty(cookie, "할일", categoryIdOf("OFFICETEL"));
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date,"
            + " related_property_id) VALUES (?, '전화', ?, current_date, ?)",
        owner.office().getId(),
        owner.membership().getId(),
        withTask);
    long withRecord = createProperty(cookie, "연락", categoryIdOf("OFFICETEL"));
    Long coordination =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id,"
                + " status, period_start_date, period_end_date) VALUES (?, ?, ?, 'VISIT_COMPLETED',"
                + " current_date, current_date) RETURNING id",
            Long.class,
            owner.office().getId(),
            createCustomer(cookie, "방문", null, owner.membership().getId()),
            owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO visit_contact_record (office_id, coordination_id, property_id, record_kind,"
            + " contact_party, contact_method, visit_starts_at, outside_approved_time,"
            + " recorded_by_membership_id, recorded_at) VALUES (?, ?, ?, 'WALK_IN', 'CUSTOMER',"
            + " 'PHONE', now(), false, ?, now())",
        owner.office().getId(),
        coordination,
        withRecord,
        owner.membership().getId());

    for (Map.Entry<Long, String> linked :
        Map.of(withTask, "TASK", withRecord, "CONTACT_RECORD").entrySet()) {
      property(cookie, linked.getKey())
          .andExpect(jsonPath("$.effect").value("ARCHIVE"))
          .andExpect(jsonPath("$.links.length()").value(1))
          .andExpect(jsonPath("$.links[0].type").value(linked.getValue()))
          .andExpect(jsonPath("$.links[0].count").value(1));
      mockMvc
          .perform(deleteAs("/api/properties/" + linked.getKey(), cookie))
          .andExpect(status().isNoContent());
      property(cookie, linked.getKey()).andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"));
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task WHERE related_property_id = ? AND title = '전화'",
                Long.class,
                withTask))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM visit_contact_record WHERE property_id = ? AND"
                    + " coordination_id = ?",
                Long.class,
                withRecord,
                coordination))
        .isEqualTo(1);
  }

  private long manualTask(
      com.sairo.be.support.fixture.TestData.Staff owner, String column, long id) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, "
            + column
            + ") VALUES (?, '전화', ?, current_date, ?) RETURNING id",
        Long.class,
        owner.office().getId(),
        owner.membership().getId(),
        id);
  }

  @Test
  void 볼_수_없는_공유_업무는_건수에서_빼고_다른_연결이_있다고만_알리며_보관으로_판정한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie ownerCookie = cookieOf(owner);
    Cookie managerCookie = cookieOf(manager);
    long draft = createProperty(managerCookie, "임시", categoryIdOf("OFFICETEL"));
    long person = createCustomer(managerCookie, "고객", null, manager.membership().getId());
    for (var target :
        Map.of("related_property_id", draft, "related_customer_id", person).entrySet()) {
      boolean property = target.getKey().equals("related_property_id");
      long id = target.getValue();
      long task = manualTask(owner, target.getKey(), id);
      (property ? property(managerCookie, id) : customer(managerCookie, id))
          .andExpect(jsonPath("$.links[0].type").value("TASK"))
          .andExpect(jsonPath("$.message").value(startsWith("보관됩니다.")));

      jdbcTemplate.update(
          "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
              + " shared_by_membership_id, created_at) VALUES (?, 'TASK', ?, ?, ?, now())",
          owner.office().getId(),
          task,
          other.membership().getId(),
          owner.membership().getId());
      (property ? property(managerCookie, id) : customer(managerCookie, id))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.effect").value("ARCHIVE"))
          .andExpect(jsonPath("$.links.length()").value(0))
          .andExpect(jsonPath("$.message").value(startsWith("다른 연결된 기록이 있어 보관됩니다.")))
          .andExpect(content().string(not(containsString("전화"))))
          .andExpect(content().string(not(containsString("할 일"))));
      (property ? property(ownerCookie, id) : customer(ownerCookie, id))
          .andExpect(jsonPath("$.effect").value("ARCHIVE"))
          .andExpect(jsonPath("$.links[0].type").value("TASK"))
          .andExpect(jsonPath("$.links[0].count").value(1));

      mockMvc
          .perform(
              deleteAs(
                  (property ? "/api/properties/" : "/api/customers/")
                      + id
                      + "?expectedEffect=ARCHIVE",
                  managerCookie))
          .andExpect(status().isNoContent());
      (property ? property(managerCookie, id) : customer(managerCookie, id))
          .andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"))
          .andExpect(jsonPath("$.links.length()").value(0));
    }
  }

  @Test
  void 정식_등록한_매물도_볼_수_없는_업무만_있으면_다른_연결이_있다고만_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(manager);
    long active = createProperty(cookie, "정식", categoryIdOf("OFFICETEL"));
    jdbcTemplate.update(
        "UPDATE property SET registration_stage = 'ACTIVE', address = '서울 어딘가 1',"
            + " managing_membership_id = ? WHERE id = ?",
        manager.membership().getId(),
        active);
    property(cookie, active)
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.message").value(startsWith("보관됩니다.")));

    long task = manualTask(owner, "related_property_id", active);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'TASK', ?, ?, ?, now())",
        owner.office().getId(),
        task,
        other.membership().getId(),
        owner.membership().getId());
    property(cookie, active)
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.links.length()").value(0))
        .andExpect(jsonPath("$.message").value(startsWith("다른 연결된 기록이 있어 보관됩니다.")));
    property(cookieOf(owner), active)
        .andExpect(jsonPath("$.links[0].type").value("TASK"))
        .andExpect(jsonPath("$.message").value(startsWith("보관됩니다.")));
  }

  @Test
  void 다른_사무소와_얽힌_병합과_계약은_알리지_않고_판정에만_쓴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var foreign = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long foreignMember = foreign.membership().getId();
    long primary = insertCustomer(office, member, "대표");
    long absorbed = insertCustomer(office, member, "거꾸로");
    long party = insertCustomer(office, member, "당사자");
    mergeRow(primary, insertCustomer(foreign.office().getId(), foreignMember, "남의 고객"), member);
    mergeRow(insertCustomer(foreign.office().getId(), foreignMember, "남의 대표"), absorbed, member);
    long foreignProperty = createProperty(cookieOf(foreign), "남의 매물", categoryIdOf("APARTMENT"));
    Long contract =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id)"
                + " VALUES (?, ?, 'SALE', ?) RETURNING id",
            Long.class,
            foreign.office().getId(),
            foreignProperty,
            foreignMember);
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name, customer_id) VALUES"
            + " (?, 'BUYER_TENANT', 1, '당사자', ?)",
        contract,
        party);

    for (long id : new long[] {primary, party}) {
      customer(cookie, id)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.effect").value("ARCHIVE"))
          .andExpect(jsonPath("$.links.length()").value(0))
          .andExpect(jsonPath("$.message").value(startsWith("다른 연결된 기록이 있어 보관됩니다.")))
          .andExpect(content().string(not(containsString("합쳐진"))))
          .andExpect(content().string(not(containsString("계약"))));
      mockMvc
          .perform(deleteAs("/api/customers/" + id + "?expectedEffect=ARCHIVE", cookie))
          .andExpect(status().isNoContent());
      assertThat(rows("customer", id)).isOne();
    }
    customer(cookie, absorbed)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("BLOCKED"))
        .andExpect(jsonPath("$.blockedBy.length()").value(0))
        .andExpect(jsonPath("$.links.length()").value(0))
        .andExpect(jsonPath("$.message").value("다른 연결된 기록이 있어 삭제하거나 보관할 수 없습니다."))
        .andExpect(content().string(not(containsString("합쳐진"))));
    assertError(
        mockMvc.perform(deleteAs("/api/customers/" + absorbed, cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 안내받은_결과와_지금의_결과가_다르면_매물과_고객을_바꾸지_않고_409로_지금의_결과를_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long draft = createProperty(cookie, "임시", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookie, "고객", null, owner.membership().getId());

    for (var target :
        Map.of(
                "/api/properties/" + draft,
                "related_property_id",
                "/api/customers/" + person,
                "related_customer_id")
            .entrySet()) {
      String url = target.getKey();
      boolean property = url.contains("properties");
      long id = property ? draft : person;
      String table = property ? "property" : "customer";
      long task = manualTask(owner, target.getValue(), id);
      (property ? property(cookie, id) : customer(cookie, id))
          .andExpect(jsonPath("$.effect").value("ARCHIVE"));
      assertError(
              mockMvc.perform(deleteAs(url + "?expectedEffect=DELETE", cookie)),
              ErrorCode.VERSION_CONFLICT)
          .andExpect(jsonPath("$.currentEffect").value("ARCHIVE"));

      jdbcTemplate.update("DELETE FROM task WHERE id = ?", task);
      assertError(
              mockMvc.perform(deleteAs(url + "?expectedEffect=ARCHIVE", cookie)),
              ErrorCode.VERSION_CONFLICT)
          .andExpect(jsonPath("$.currentEffect").value("DELETE"));
      assertError(
          mockMvc.perform(deleteAs(url + "?expectedEffect=BLOCKED", cookie)),
          ErrorCode.INVALID_REQUEST);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT deleted_at IS NULL FROM " + table + " WHERE id = ?", Boolean.class, id))
          .isTrue();

      (property ? property(cookie, id) : customer(cookie, id))
          .andExpect(jsonPath("$.effect").value("DELETE"));
      mockMvc
          .perform(deleteAs(url + "?expectedEffect=DELETE", cookie))
          .andExpect(status().isNoContent());
      assertThat(rows(table, id)).isZero();
    }
  }

  @Test
  void 안내받은_대로_보관이면_매물과_고객을_보관한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long draft = createProperty(cookie, "임시", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookie, "고객", null, owner.membership().getId());
    manualTask(owner, "related_property_id", draft);
    manualTask(owner, "related_customer_id", person);

    mockMvc
        .perform(deleteAs("/api/properties/" + draft + "?expectedEffect=ARCHIVE", cookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(deleteAs("/api/customers/" + person + "?expectedEffect=ARCHIVE", cookie))
        .andExpect(status().isNoContent());
    property(cookie, draft).andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"));
    customer(cookie, person).andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"));
  }

  @Test
  void 쓰기가_제한된_사무소에는_미리보기도_실제_삭제와_같은_이유로_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long draft = createProperty(cookie, "제한", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookie, "제한", null, owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, past_due_since) VALUES (?, 'SOLO',"
            + " 'PAST_DUE_RESTRICTED', now() - interval '9 days')",
        owner.office().getId());

    assertError(property(cookie, draft), ErrorCode.OFFICE_WRITE_RESTRICTED);
    assertError(customer(cookie, person), ErrorCode.OFFICE_WRITE_RESTRICTED);
    assertError(
        mockMvc.perform(deleteAs("/api/properties/" + draft, cookie)),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
    assertError(
        mockMvc.perform(deleteAs("/api/customers/" + person, cookie)),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
  }

  @Test
  void 체결된_계약이_있는_매물과_합쳐진_고객은_막는_이유를_답하고_실제로도_막힌다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long signed = createProperty(cookie, "계약", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
            + " balance_due_date, sale_price) VALUES (?, ?, 'SALE', ?, 'SIGNED', 'a', 'b',"
            + " '2026-01-01', '2026-02-01', 1)",
        owner.office().getId(),
        signed,
        owner.membership().getId());
    property(cookie, signed)
        .andExpect(jsonPath("$.effect").value("BLOCKED"))
        .andExpect(jsonPath("$.restorable").value(false))
        .andExpect(jsonPath("$.blockedBy[0].type").value("SIGNED_CONTRACT"));
    assertError(
        mockMvc.perform(deleteAs("/api/properties/" + signed, cookie)),
        ErrorCode.PROPERTY_HAS_ACTIVE_CONTRACT);

    long primary = createCustomer(cookie, "대표", null, owner.membership().getId());
    long merged = createCustomer(cookie, "병합", null, owner.membership().getId());
    mergeRow(primary, merged, owner.membership().getId());
    customer(cookie, merged)
        .andExpect(jsonPath("$.effect").value("BLOCKED"))
        .andExpect(jsonPath("$.blockedBy[0].type").value("MERGED_INTO_OTHER"));
    assertError(
        mockMvc.perform(deleteAs("/api/customers/" + merged, cookie)),
        ErrorCode.INVALID_TRANSITION);
    customer(cookie, primary)
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.links[0].type").value("MERGED_CUSTOMER"));
  }

  @Test
  void 담당이_아니라_삭제할_수_없는_중개사에게는_미리보기도_같은_이유로_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var colleague = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long draft = createProperty(cookieOf(manager), "담당", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookieOf(manager), "담당", null, manager.membership().getId());

    assertError(property(cookieOf(colleague), draft), ErrorCode.FORBIDDEN);
    assertError(customer(cookieOf(colleague), person), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(deleteAs("/api/properties/" + draft, cookieOf(colleague))),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(deleteAs("/api/customers/" + person, cookieOf(colleague))),
        ErrorCode.FORBIDDEN);
    property(cookieOf(manager), draft).andExpect(jsonPath("$.effect").value("DELETE"));
    customer(cookieOf(manager), person).andExpect(jsonPath("$.effect").value("DELETE"));
  }

  @Test
  void 다른_사무소_자료는_없는_것으로_답하고_중개보조원과_비로그인은_막는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long draft = createProperty(cookieOf(owner), "격리", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookieOf(owner), "격리", null, owner.membership().getId());

    assertError(property(cookieOf(other), draft), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(customer(cookieOf(other), person), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(property(cookieOf(deputy), draft), ErrorCode.FORBIDDEN);
    assertError(customer(cookieOf(deputy), person), ErrorCode.FORBIDDEN);
    assertError(property(null, draft), ErrorCode.UNAUTHENTICATED);
  }
}
