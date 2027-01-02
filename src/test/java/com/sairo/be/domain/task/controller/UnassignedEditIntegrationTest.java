package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.WorkEditService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class UnassignedEditIntegrationTest extends ImportIntegrationTestBase {

  @Autowired private WorkEditService edits;
  @Autowired private TransactionTemplate transactions;

  @Test
  void 담당이_아닌_소속공인중개사도_고객을_고치고_보관하고_복원하며_이력이_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long ownerId = owner.membership().getId();
    long customer = createCustomer(boss, "합성 고객", null, ownerId);
    long property = createProperty(boss, "합성 매물", categoryIdOf("OFFICETEL"));
    linkOwnerOccupant(owner.office().getId(), property, customer, "OWNER", "2024-01-01");
    String url = "/api/customers/" + customer;

    mockMvc
        .perform(jsonPatchAs(url, "{\"memo\":\"확인\"}", member, customerVersion(customer)))
        .andExpect(status().isOk());
    assertEdited(owner, "CUSTOMER", customer, agent, "memo");
    mockMvc
        .perform(
            jsonPatchAs(
                url,
                "{\"managingMembershipId\":" + agent.membership().getId() + "}",
                member,
                customerVersion(customer)))
        .andExpect(status().isOk());
    assertEdited(owner, "CUSTOMER", customer, agent, "managingMembershipId");
    jdbcTemplate.update(
        "UPDATE customer SET managing_membership_id = ? WHERE id = ?", ownerId, customer);

    mockMvc
        .perform(authedGet("/api/deletion-effects/customers/" + customer, member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("ARCHIVE"));
    mockMvc.perform(deleteAs(url, member)).andExpect(status().isNoContent());
    assertThat(archived("customer", customer)).isTrue();
    mockMvc
        .perform(authedGet("/api/deletion-effects/customers/" + customer, member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.restorable").value(true));
    mockMvc.perform(jsonPostAs(url + "/restore", "{}", member)).andExpect(status().isOk());
    assertThat(archived("customer", customer)).isFalse();
  }

  @Test
  void 담당이_아닌_소속공인중개사도_매물을_고치고_분류를_바꾸고_보관하고_복원하며_이력이_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long ownerId = owner.membership().getId();
    long property = createProperty(boss, "합성 매물", categoryIdOf("OFFICETEL"));
    long customer = createCustomer(boss, "합성 고객", null, ownerId);
    linkOwnerOccupant(owner.office().getId(), property, customer, "OWNER", "2024-01-01");
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = ?", ownerId, property);
    String url = "/api/properties/" + property;

    mockMvc
        .perform(jsonPatchAs(url, "{\"memo\":\"확인\"}", member, propertyVersion(property)))
        .andExpect(status().isOk());
    assertEdited(owner, "PROPERTY", property, agent, "memo");
    mockMvc
        .perform(
            jsonPatchAs(
                url + "/category",
                "{\"categoryId\":" + categoryIdOf("APARTMENT") + "}",
                member,
                propertyVersion(property)))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet("/api/deletion-effects/properties/" + property, member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("ARCHIVE"));
    mockMvc.perform(deleteAs(url, member)).andExpect(status().isNoContent());
    assertThat(archived("property", property)).isTrue();
    mockMvc.perform(jsonPostAs(url + "/restore", "{}", member)).andExpect(status().isOk());
    assertThat(archived("property", property)).isFalse();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT event_type FROM entity_lifecycle_event WHERE property_id = ?"
                    + " AND recorded_by_membership_id = ? ORDER BY id",
                String.class,
                property,
                agent.membership().getId()))
        .hasSize(3);
  }

  @Test
  void 중개보조원과_다른_사무소는_꺼져_있어도_고객과_매물을_바꾸지_못한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    Cookie foreign = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long customer = createCustomer(boss, "합성 고객", null, owner.membership().getId());
    long property = createProperty(boss, "합성 매물", categoryIdOf("OFFICETEL"));
    String category = "{\"categoryId\":" + categoryIdOf("APARTMENT") + "}";

    for (boolean outside : new boolean[] {false, true}) {
      Cookie caller = outside ? foreign : deputy;
      ErrorCode expected = outside ? ErrorCode.RESOURCE_NOT_FOUND : ErrorCode.FORBIDDEN;
      for (String url : List.of("/api/customers/" + customer, "/api/properties/" + property)) {
        assertError(mockMvc.perform(jsonPatchAs(url, "{\"memo\":\"x\"}", caller, 1)), expected);
        assertError(mockMvc.perform(deleteAs(url, caller)), expected);
        assertError(mockMvc.perform(jsonPostAs(url + "/restore", "{}", caller)), expected);
      }
      assertError(
          mockMvc.perform(
              jsonPatchAs("/api/properties/" + property + "/category", category, caller, 1)),
          expected);
      for (String url :
          List.of(
              "/api/deletion-effects/customers/" + customer,
              "/api/deletion-effects/properties/" + property)) {
        assertError(mockMvc.perform(authedGet(url, caller)), expected);
      }
    }
    assertThat(archived("customer", customer)).isFalse();
    assertThat(archived("property", property)).isFalse();
    assertThat(count("work_edit_event")).isZero();
  }

  @Test
  void 잠금을_얻은_뒤_소속과_계정과_역할이_달라졌으면_꺼져_있어도_막는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long manager = owner.membership().getId();
    long customer = insertCustomer(owner.office().getId(), manager, "합성 고객");
    var principal = agent.principal();
    assertThatCode(() -> require(principal, customer, manager)).doesNotThrowAnyException();

    var foreign = newStaff(OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    for (StaffPrincipal denied :
        List.of(
            new StaffPrincipal(
                agent.user().getId(),
                agent.membership().getId(),
                foreign.office().getId(),
                "직원",
                StaffRole.AGENT),
            new StaffPrincipal(
                foreign.user().getId(),
                agent.membership().getId(),
                owner.office().getId(),
                "직원",
                StaffRole.AGENT),
            new StaffPrincipal(
                deputy.user().getId(),
                deputy.membership().getId(),
                owner.office().getId(),
                "직원",
                StaffRole.AGENT))) {
      assertDenied(denied, customer, manager);
    }
    for (String status : List.of("SUSPENDED", "PENDING")) {
      jdbcTemplate.update(
          "UPDATE office_membership SET status = ? WHERE id = ?",
          status,
          agent.membership().getId());
      assertDenied(principal, customer, manager);
    }
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'APPROVED' WHERE id = ?",
        agent.membership().getId());
    assertThatCode(() -> require(principal, customer, manager)).doesNotThrowAnyException();
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        agent.user().getId());
    assertDenied(principal, customer, manager);
  }

  @Test
  void 가져온_매물은_올린_직원이_담당이_아니어도_활성화하지만_되돌리기는_대표와_담당자만_한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var uploader = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(uploader);
    Cookie colleague = cookieOf(manager);
    long batch = readyPropertyBatch(member, "G-1,담당다름,,,,,,");
    executeBatch(member, batch);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE office_id = ?",
        manager.membership().getId(),
        owner.office().getId());
    String url = "/api/import-batches/" + batch + "/property-activation";
    JsonNode row = page(url, member);
    assertThat(row.get("reason").asString()).isEqualTo("ADDRESS_REQUIRED");
    long id = row.get("propertyId").longValue();

    long version = propertyVersion(id);
    assertThat(send(url, member, item(id, version + 1, "가상로 1"))).isEqualTo("VERSION_CONFLICT");
    assertThat(send(url, colleague, item(id, version, "가상로 1"))).isEqualTo("RESOURCE_NOT_FOUND");
    assertThat(send(url, member, item(id, version, "가상로 1"))).isEqualTo("ACTIVATED");

    Cookie boss = cookieOf(owner);
    long activated = propertyVersion(id);
    String undo = url + "/undo";
    assertThat(page(url, member).get("undoable").booleanValue()).isFalse();
    assertThat(send(undo, member, item(id, activated, null))).isEqualTo("EDIT_NOT_ALLOWED");
    assertError(
        mockMvc.perform(jsonPostAs(undo, body(item(id, activated, null)), colleague)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(propertyVersion(id)).isEqualTo(activated);
    assertThat(page(url, boss).get("undoable").booleanValue()).isTrue();
    assertThat(send(undo, boss, item(id, activated + 1, null))).isEqualTo("VERSION_CONFLICT");
    share(
            "/api/work/shares/PROPERTY/" + id,
            boss,
            List.of(),
            List.of(uploader.membership().getId()))
        .andExpect(status().isOk());
    assertThat(page(url, member).get("undoable").booleanValue()).isFalse();
    assertThat(send(undo, member, item(id, activated, null))).isEqualTo("EDIT_NOT_ALLOWED");
    assertThat(propertyVersion(id)).isEqualTo(activated);
    assertThat(send(undo, boss, item(id, activated, null))).isEqualTo("RESTORED");

    assertThat(send(url, member, item(id, propertyVersion(id), "가상로 1"))).isEqualTo("ACTIVATED");
    mockMvc
        .perform(
            jsonPatchAs("/api/properties/" + id, "{\"memo\":\"확인\"}", member, propertyVersion(id)))
        .andExpect(status().isOk());
    assertThat(page(url, boss).get("undoable").booleanValue()).isFalse();
    assertThat(send(undo, boss, item(id, propertyVersion(id), null))).isEqualTo("FOLLOW_UP_EDIT");

    long own = readyPropertyBatch(member, "G-2,본인담당,,,,,,");
    executeBatch(member, own);
    String mine = "/api/import-batches/" + own + "/property-activation";
    long assigned = page(mine, member).get("propertyId").longValue();
    assertThat(send(mine, member, item(assigned, propertyVersion(assigned), "가상로 2")))
        .isEqualTo("ACTIVATED");
    assertThat(manager("property", assigned)).isEqualTo(uploader.membership().getId());
    assertThat(page(mine, member).get("undoable").booleanValue()).isTrue();
    assertThat(send(mine + "/undo", member, item(assigned, propertyVersion(assigned), null)))
        .isEqualTo("RESTORED");
  }

  @Test
  void 중개보조원은_꺼져_있어도_담당자가_있거나_본인이_저장하지_않은_초안을_활성화하지_못한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + deputy.membership().getId(),
                "{\"allowed\":true}",
                boss,
                null))
        .andExpect(status().isOk());
    Cookie member = cookieOf(deputy);
    long assigned = readyPropertyBatch(member, "D-1,담당있음,,,,,,");
    executeBatch(member, assigned);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE office_id = ?",
        owner.membership().getId(),
        owner.office().getId());
    long savedByOwner = readyPropertyBatch(member, "D-2,대표가저장,,,,,,");
    executeBatch(boss, savedByOwner);
    jdbcTemplate.update("UPDATE property SET managing_membership_id = NULL WHERE name = '대표가저장'");

    for (long batch : new long[] {assigned, savedByOwner}) {
      String url = "/api/import-batches/" + batch + "/property-activation";
      JsonNode row = page(url, member);
      assertThat(row.get("reason").asString()).isEqualTo("MANAGER_UNAVAILABLE");
      long id = row.get("propertyId").longValue();
      assertThat(send(url, member, item(id, propertyVersion(id), "가상로 " + id)))
          .isEqualTo("MANAGER_UNAVAILABLE");
      assertThat(send(url, boss, item(id, propertyVersion(id), "가상로 " + id)))
          .isEqualTo("ACTIVATED");
      assertThat(page(url, member).get("undoable").booleanValue()).isFalse();
      assertThat(send(url + "/undo", member, item(id, propertyVersion(id), null)))
          .isEqualTo("EDIT_NOT_ALLOWED");
    }
  }

  @Test
  void 담당자가_없는_초안은_목록과_미리보기가_기본_담당자가_있는지를_같게_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + deputy.membership().getId(),
                "{\"allowed\":true}",
                cookieOf(owner),
                null))
        .andExpect(status().isOk());
    long byAgent = readyPropertyBatch(cookieOf(agent), "N-1,직원초안,,,,,,");
    executeBatch(cookieOf(agent), byAgent);
    long byDeputy = readyPropertyBatch(cookieOf(deputy), "N-2,보조원초안,,,,,,");
    executeBatch(cookieOf(deputy), byDeputy);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = NULL, address = '시험로 ' || id"
            + " WHERE office_id = ?",
        owner.office().getId());
    Cookie boss = cookieOf(owner);

    Long ownerId = owner.membership().getId();
    Long agentId = agent.membership().getId();
    assertSameReason(cookieOf(agent), byAgent, "READY", agentId);
    assertSameReason(boss, byAgent, "READY", ownerId);
    assertSameReason(cookieOf(deputy), byDeputy, "READY", ownerId);
    jdbcTemplate.update("UPDATE office_membership SET status = 'SUSPENDED' WHERE id = ?", ownerId);
    assertSameReason(cookieOf(agent), byAgent, "READY", agentId);
    assertSameReason(cookieOf(deputy), byDeputy, "MANAGER_UNAVAILABLE", null);

    JsonNode draft = page(url(byAgent), cookieOf(agent));
    assertThat(
            send(
                url(byAgent),
                cookieOf(agent),
                item(draft.get("propertyId").longValue(), draft.get("version").longValue(), null)))
        .isEqualTo("ACTIVATED");
    assertThat(manager("property", draft.get("propertyId").longValue())).isEqualTo(agentId);
  }

  private static String url(long batch) {
    return "/api/import-batches/" + batch + "/property-activation";
  }

  private void assertSameReason(Cookie cookie, long batch, String expected, Long defaultManager)
      throws Exception {
    String url = url(batch);
    JsonNode shown =
        AuthFlowSupport.json(
                mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn())
            .path("defaultManagingMembershipId");
    assertThat(shown.isNumber() ? shown.longValue() : null).isEqualTo(defaultManager);
    JsonNode row = page(url, cookie);
    assertThat(row.get("reason").asString()).isEqualTo(expected);
    assertThat(row.path("managingMembershipId").isNumber()).isFalse();
    String preview =
        body(item(row.get("propertyId").longValue(), row.get("version").longValue(), null))
            .replace("\"confirm\":true", "\"confirm\":false");
    mockMvc
        .perform(jsonPostAs(url, preview, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value(expected));
    mockMvc
        .perform(
            jsonPostAs(
                "/api/bulk-jobs/preview",
                "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"IMPORT_BATCH\","
                    + "\"batchId\":"
                    + batch
                    + "}}",
                cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.breakdown.length()").value(1))
        .andExpect(jsonPath("$.breakdown[0].reason").value(expected));
  }

  @Test
  void 일괄_작업의_미리보기와_실행은_담당이_아닌_매물도_같게_처리한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var uploader = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(uploader);
    long batch = readyPropertyBatch(member, "B-1,합성초안1,,,,,,", "B-2,합성초안2,,,,,,");
    executeBatch(member, batch);
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 ' || id, managing_membership_id = ?"
            + " WHERE office_id = ?",
        owner.membership().getId(),
        owner.office().getId());
    String body =
        "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"IMPORT_BATCH\",\"batchId\":"
            + batch
            + "}}";
    mockMvc
        .perform(jsonPostAs("/api/bulk-jobs/preview", body, member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.breakdown.length()").value(1))
        .andExpect(jsonPath("$.breakdown[0].reason").value("READY"))
        .andExpect(jsonPath("$.breakdown[0].count").value(2));
    long job =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs("/api/bulk-jobs", body, member))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("jobId")
            .longValue();
    mockMvc
        .perform(authedGet("/api/bulk-jobs/" + job, member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.succeeded").value(2))
        .andExpect(jsonPath("$.failed").value(0));
  }

  @Test
  void 담당이_아닌_소속공인중개사도_고객과_매물을_재배정하고_공유를_바꾸며_받는_사람과_동시_변경은_확인한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var outsider = newStaff(OfficeMembershipRole.OWNER);
    long ownerId = owner.membership().getId();
    long agentId = agent.membership().getId();
    long deputyId = deputy.membership().getId();
    long outsiderId = outsider.membership().getId();
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long customer = insertCustomer(owner.office().getId(), ownerId, "합성 고객");
    long property = createProperty(boss, "합성 매물", categoryIdOf("OFFICETEL"));
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = ?", ownerId, property);

    for (String type : List.of("CUSTOMER", "PROPERTY")) {
      long id = "CUSTOMER".equals(type) ? customer : property;
      String table = type.toLowerCase(Locale.ROOT);
      String shares = "/api/work/shares/" + type + "/" + id;
      share(shares, boss, List.of(), List.of(ownerId)).andExpect(status().isOk());
      assertError(share(shares, member, List.of(), List.of(agentId)), ErrorCode.VERSION_CONFLICT);
      for (long denied : new long[] {deputyId, outsiderId}) {
        share(shares, member, List.of(ownerId), List.of(denied))
            .andExpect(status().is4xxClientError());
      }
      assertError(
          share(shares, cookieOf(deputy), List.of(ownerId), List.of()), ErrorCode.FORBIDDEN);
      assertError(
          share(shares, cookieOf(outsider), List.of(ownerId), List.of()),
          ErrorCode.RESOURCE_NOT_FOUND);
      assertThat(sharedWith(type, id)).containsExactly(ownerId);
      share(shares, member, List.of(ownerId), List.of(agentId)).andExpect(status().isOk());
      assertThat(sharedWith(type, id)).containsExactly(agentId);

      long version = version(table, id);
      assertError(reassign(member, type, id, version + 1, agentId), ErrorCode.VERSION_CONFLICT);
      for (long denied : new long[] {deputyId, outsiderId}) {
        reassign(member, type, id, version, denied).andExpect(status().is4xxClientError());
      }
      assertError(reassign(cookieOf(deputy), type, id, version, deputyId), ErrorCode.FORBIDDEN);
      assertThat(manager(table, id)).isEqualTo(ownerId);
      reassign(member, type, id, version, agentId).andExpect(status().isOk());
      assertThat(manager(table, id)).isEqualTo(agentId);
    }
  }

  @Test
  void 업무의_재배정과_공유는_꺼져_있어도_참여하지_않은_직원에게_열리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long managerId = manager.membership().getId();
    long agentId = agent.membership().getId();
    long task =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/tasks",
                            "{\"title\":\"합성 업무\",\"dueDate\":\"2027-02-01\","
                                + "\"assigneeMembershipId\":"
                                + managerId
                                + "}",
                            cookieOf(owner)))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("taskId")
            .longValue();
    String shares = "/api/work/shares/TASK/" + task;
    share(shares, cookieOf(owner), List.of(), List.of(managerId)).andExpect(status().isOk());

    assertError(
        share(shares, cookieOf(agent), List.of(managerId), List.of(managerId, agentId)),
        ErrorCode.FORBIDDEN);
    assertError(
        reassign(cookieOf(agent), "TASK", task, version("task", task), agentId),
        ErrorCode.FORBIDDEN);
    assertThat(sharedWith("TASK", task)).containsExactly(managerId);
  }

  private ResultActions share(String url, Cookie cookie, List<Long> expected, List<Long> desired)
      throws Exception {
    return mockMvc.perform(
        jsonPutAs(
            url,
            "{\"expectedMembershipIds\":" + expected + ",\"membershipIds\":" + desired + "}",
            cookie,
            null));
  }

  private ResultActions reassign(Cookie cookie, String type, long id, long version, long to)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/work/reassign",
            "{\"toMembershipId\":"
                + to
                + ",\"items\":[{\"targetType\":\""
                + type
                + "\",\"targetId\":"
                + id
                + ",\"version\":"
                + version
                + "}]}",
            cookie));
  }

  private List<Long> sharedWith(String type, long id) {
    return jdbcTemplate.queryForList(
        "SELECT membership_id FROM work_share WHERE target_type = ? AND target_id = ?",
        Long.class,
        type,
        id);
  }

  private long version(String table, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT version FROM " + table + " WHERE id = ?", Long.class, id);
  }

  private long manager(String table, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT managing_membership_id FROM " + table + " WHERE id = ?", Long.class, id);
  }

  private void require(StaffPrincipal actor, long customer, long manager) {
    transactions.executeWithoutResult(
        tx -> edits.requireEditor(actor, "CUSTOMER", customer, manager, true));
  }

  private void assertDenied(StaffPrincipal actor, long customer, long manager) {
    assertThatThrownBy(() -> require(actor, customer, manager))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
  }

  private void assertEdited(
      TestData.Staff owner, String type, long id, TestData.Staff editor, String field)
      throws Exception {
    mockMvc
        .perform(authedGet("/api/work/edits/" + type + "/" + id, cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].actorMembershipId").value(editor.membership().getId()))
        .andExpect(jsonPath("$.items[0].changedFields[0]").value(field));
  }

  private boolean archived(String table, long id) {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "SELECT deleted_at IS NOT NULL FROM " + table + " WHERE id = ?", Boolean.class, id));
  }

  private JsonNode page(String url, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn())
        .get("items")
        .get(0);
  }

  private static String item(long id, long version, String address) {
    return "{\"propertyId\":"
        + id
        + ",\"version\":"
        + version
        + (address == null ? "" : ",\"address\":\"" + address + "\"")
        + "}";
  }

  private static String body(String item) {
    return "{\"confirm\":true,\"items\":[" + item + "]}";
  }

  private String send(String url, Cookie cookie, String item) throws Exception {
    List<String> statuses = new ArrayList<>();
    AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(url, body(item), cookie))
                .andExpect(status().isOk())
                .andReturn())
        .get("items")
        .forEach(row -> statuses.add(row.get("status").asString()));
    assertThat(statuses).hasSize(1);
    return statuses.getFirst();
  }
}
