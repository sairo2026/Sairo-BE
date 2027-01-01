package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.OfficeDataPurger;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.access.OfficeWriteRestrictionInterceptor;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.HeldTable;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class DemandMatchExclusionIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private OfficeDataPurger purger;

  private TestData.Staff owner;
  private Cookie cookie;

  @BeforeEach
  void setUp() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
  }

  private long listedProperty(TestData.Staff staff, String name) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
                + " managing_membership_id, registration_stage) VALUES (?, ?, ?, '서울 마포구 1',"
                + " 'VACANT', ?, 'ACTIVE') RETURNING id",
            Long.class,
            staff.office().getId(),
            categoryIdOf("OFFICETEL"),
            name,
            staff.membership().getId());
    long propertyId = id == null ? -1 : id;
    insertOffer(propertyId, "SALE", "AVAILABLE", 500_000_000L, null, null);
    return propertyId;
  }

  private long customer(TestData.Staff staff, String name) {
    return insertCustomer(staff.office().getId(), staff.membership().getId(), name);
  }

  private long condition(long customer) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')"
                + " RETURNING id",
            Long.class,
            customer);
    return id == null ? -1 : id;
  }

  private static String exclusions(long condition) {
    return "/api/demand-conditions/" + condition + "/excluded-properties";
  }

  private ResultActions exclude(long condition, long property, String body, Cookie by)
      throws Exception {
    return mockMvc.perform(jsonPutAs(exclusions(condition) + "/" + property, body, by, null));
  }

  private ResultActions restore(long condition, long property, Cookie by) throws Exception {
    return mockMvc.perform(deleteAs(exclusions(condition) + "/" + property, by));
  }

  private JsonNode read(String url) throws Exception {
    return read(url, cookie);
  }

  private JsonNode read(String url, Cookie by) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(url, by)).andExpect(status().isOk()).andReturn());
  }

  private static String propertiesOf(long condition) {
    return "/api/demand-conditions/" + condition + "/matching-properties";
  }

  private static String customersOf(long property) {
    return "/api/properties/" + property + "/matching-customers";
  }

  private static List<Long> ids(JsonNode page, String field) {
    List<Long> ids = new ArrayList<>();
    page.get("items").forEach(item -> ids.add(item.get(field).longValue()));
    return ids;
  }

  private static JsonNode item(JsonNode page, String field, long id) {
    for (JsonNode item : page.get("items")) {
      if (item.get(field).longValue() == id) {
        return item;
      }
    }
    throw new AssertionError(field + " " + id + " 없음: " + page);
  }

  private long rows(String sql, Object... args) {
    Long count = jdbcTemplate.queryForObject(sql, Long.class, args);
    return count == null ? -1 : count;
  }

  @Test
  void 제외한_짝은_두_방향에서_함께_빠지고_보기를_고르면_제외_여부와_함께_나온다() throws Exception {
    long excluded = listedProperty(owner, "뺄 매물");
    long kept = listedProperty(owner, "남길 매물");
    long first = condition(customer(owner, "첫 고객"));
    long second = condition(customer(owner, "둘째 고객"));

    exclude(first, excluded, "{\"reason\":\"CUSTOMER_DECLINED\"}", cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.conditionId").value(first))
        .andExpect(jsonPath("$.propertyId").value(excluded))
        .andExpect(jsonPath("$.excluded").value(true))
        .andExpect(jsonPath("$.exclusion.reason").value("CUSTOMER_DECLINED"))
        .andExpect(jsonPath("$.exclusion.excludedByName").value(owner.user().getName()))
        .andExpect(jsonPath("$.exclusion.excludedAt").isNotEmpty());

    assertThat(ids(read(propertiesOf(first)), "propertyId")).containsExactly(kept);
    assertThat(ids(read(propertiesOf(second)), "propertyId"))
        .containsExactlyInAnyOrder(excluded, kept);
    assertThat(ids(read(customersOf(excluded)), "conditionId")).containsExactly(second);
    assertThat(ids(read(customersOf(kept)), "conditionId")).containsExactly(second, first);
    JsonNode visible = item(read(propertiesOf(first)), "propertyId", kept);
    assertThat(visible.get("excluded").booleanValue()).isFalse();
    assertThat(visible.get("exclusion").isNull()).isTrue();

    JsonNode forward = read(propertiesOf(first) + "?includeExcluded=true");
    assertThat(ids(forward, "propertyId")).containsExactlyInAnyOrder(excluded, kept);
    JsonNode backward = read(customersOf(excluded) + "?includeExcluded=true");
    assertThat(ids(backward, "conditionId")).containsExactly(second, first);
    JsonNode hidden = item(forward, "propertyId", excluded);
    assertThat(hidden.get("excluded").booleanValue()).isTrue();
    assertThat(hidden.get("exclusion").get("reason").asString()).isEqualTo("CUSTOMER_DECLINED");
    assertThat(item(backward, "conditionId", first).get("exclusion"))
        .isEqualTo(hidden.get("exclusion"));
    assertThat(item(backward, "conditionId", first).get("reasons"))
        .isEqualTo(hidden.get("reasons"));
    assertThat(item(forward, "propertyId", kept).get("excluded").booleanValue()).isFalse();
    assertThat(item(backward, "conditionId", second).get("excluded").booleanValue()).isFalse();

    restore(first, excluded, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.excluded").value(false))
        .andExpect(jsonPath("$.exclusion").doesNotExist());
    assertThat(ids(read(propertiesOf(first)), "propertyId"))
        .containsExactlyInAnyOrder(excluded, kept);
    assertThat(ids(read(customersOf(excluded)), "conditionId")).containsExactly(second, first);
  }

  @Test
  void 제외한_것이_많아도_쪽마다_정해진_건수를_채우고_빠짐과_겹침이_없다() throws Exception {
    long customer = customer(owner, "희망");
    long wanted = condition(customer);
    long target = listedProperty(owner, "매물 0");
    for (int i = 1; i < 90; i++) {
      listedProperty(owner, "매물 " + i);
    }
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type)"
            + " SELECT ?, 'SALE' FROM generate_series(1, 89)",
        customer);
    String insert =
        "INSERT INTO demand_match_exclusion (office_id, demand_condition_id, property_id,"
            + " excluded_at, excluded_by_membership_id) ";
    long member = owner.membership().getId();
    jdbcTemplate.update(
        insert
            + "SELECT p.office_id, ?, p.id, now(), ? FROM property p WHERE p.office_id = ?"
            + " AND p.id % 3 = 0",
        wanted,
        member,
        owner.office().getId());
    jdbcTemplate.update(
        insert
            + "SELECT ?, d.id, ?, now(), ? FROM customer_demand_condition d WHERE d.customer_id = ?"
            + " AND d.id % 3 = 0 ON CONFLICT DO NOTHING",
        owner.office().getId(),
        target,
        member,
        customer);

    String active =
        " NOT EXISTS (SELECT FROM demand_match_exclusion x WHERE x.demand_condition_id = d.id AND"
            + " x.property_id = p.id)";
    List<Long> properties =
        jdbcTemplate.queryForList(
            "SELECT p.id FROM property p, customer_demand_condition d WHERE p.office_id = ? AND"
                + " d.id = ? AND"
                + active
                + " ORDER BY p.updated_at DESC, p.id DESC",
            Long.class,
            owner.office().getId(),
            wanted);
    List<Long> conditions =
        jdbcTemplate.queryForList(
            "SELECT d.id FROM property p, customer_demand_condition d WHERE p.id = ? AND"
                + " d.customer_id = ? AND"
                + active
                + " ORDER BY d.id DESC",
            Long.class,
            target,
            customer);
    assertThat(properties).hasSizeBetween(51, 74);
    assertThat(conditions).hasSizeBetween(51, 74);
    assertThat(walk(propertiesOf(wanted), "", "propertyId")).containsExactlyElementsOf(properties);
    assertThat(walk(customersOf(target), "", "conditionId")).containsExactlyElementsOf(conditions);
    assertThat(walk(propertiesOf(wanted), "&includeExcluded=true", "propertyId"))
        .hasSize(90)
        .doesNotHaveDuplicates();
    assertThat(walk(customersOf(target), "&includeExcluded=true", "conditionId"))
        .hasSize(90)
        .doesNotHaveDuplicates();
  }

  private List<Long> walk(String url, String option, String field) throws Exception {
    JsonNode page = read(url + "?size=25" + option);
    List<Long> all = new ArrayList<>(ids(page, field));
    while (page.get("hasNext").asBoolean()) {
      assertThat(page.get("items").size()).isEqualTo(25);
      page = read(url + "?size=25" + option + "&cursor=" + page.get("nextCursor").asString());
      assertThat(page.get("items").size()).isPositive();
      all.addAll(ids(page, field));
    }
    return all;
  }

  @Test
  void 반복해도_기록은_하나이고_되돌린_뒤_다시_빼면_이력이_이어지며_다른_업무는_생기지_않는다() throws Exception {
    long property = listedProperty(owner, "매물");
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long customer = customer(agent, "고객");
    long wanted = condition(customer);
    String others =
        "SELECT (SELECT count(*) FROM task) || ':' || (SELECT count(*) FROM notification) || ':' ||"
            + " (SELECT count(*) FROM visit_coordination) || ':' || (SELECT count(*) FROM contract)"
            + " || ':' || (SELECT count(*) FROM customer_consultation) || ':' || (SELECT count(*)"
            + " FROM customer_property_interest) || ':' || (SELECT count(*) FROM"
            + " entity_lifecycle_event) || ':' || (SELECT version || '/' || updated_at FROM"
            + " customer WHERE id = ?) || ':' || (SELECT version || '/' || updated_at FROM property"
            + " WHERE id = ?)";
    String before = jdbcTemplate.queryForObject(others, String.class, customer, property);

    restore(wanted, property, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.excluded").value(false));
    JsonNode first =
        AuthFlowSupport.json(
            exclude(wanted, property, "{}", cookie).andExpect(status().isOk()).andReturn());
    assertThat(first.get("exclusion").get("reason").isNull()).isTrue();
    JsonNode again =
        AuthFlowSupport.json(
            exclude(wanted, property, "{\"reason\":\"OTHER\"}", cookieOf(agent))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(again).isEqualTo(first);
    for (int i = 0; i < 2; i++) {
      restore(wanted, property, cookieOf(agent))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.excluded").value(false));
    }
    mockMvc
        .perform(jsonPutAs(exclusions(wanted) + "/" + property, "{\"reason\":null}", cookie, null))
        .andExpect(status().isOk());

    JsonNode history = read(exclusions(wanted));
    assertThat(history.get("items").size()).isEqualTo(2);
    assertThat(history.get("hasNext").booleanValue()).isFalse();
    JsonNode current = history.get("items").get(0);
    JsonNode past = history.get("items").get(1);
    assertThat(current.get("propertyName").asString()).isEqualTo("매물");
    assertThat(current.get("restoredAt").isNull()).isTrue();
    assertThat(current.get("restoredByName").isNull()).isTrue();
    assertThat(past.get("excludedAt")).isEqualTo(first.get("exclusion").get("excludedAt"));
    assertThat(past.get("excludedByName").asString()).isEqualTo(owner.user().getName());
    assertThat(past.get("restoredAt").isNull()).isFalse();
    assertThat(past.get("restoredByName").asString()).isEqualTo(agent.user().getName());
    assertThat(jdbcTemplate.queryForObject(others, String.class, customer, property))
        .isEqualTo(before);
  }

  @Test
  void 이력은_보는_사이에_새로_빼도_다음_쪽에서_겹치거나_빠지지_않는다() throws Exception {
    long wanted = condition(customer(owner, "고객"));
    List<Long> expected = new ArrayList<>();
    for (int i = 0; i < 60; i++) {
      long property = listedProperty(owner, "매물 " + i);
      jdbcTemplate.update(
          "INSERT INTO demand_match_exclusion (office_id, demand_condition_id, property_id,"
              + " excluded_at, excluded_by_membership_id) VALUES (?, ?, ?, now(), ?)",
          owner.office().getId(),
          wanted,
          property,
          owner.membership().getId());
      expected.addFirst(property);
    }

    JsonNode page = read(exclusions(wanted) + "?size=25");
    List<Long> seen = new ArrayList<>(ids(page, "propertyId"));
    exclude(wanted, listedProperty(owner, "새로 뺀 매물"), "{}", cookie).andExpect(status().isOk());
    while (page.get("hasNext").asBoolean()) {
      page = read(exclusions(wanted) + "?size=25&cursor=" + page.get("nextCursor").asString());
      seen.addAll(ids(page, "propertyId"));
    }

    assertThat(seen).containsExactlyElementsOf(expected);
    assertThat(page.get("nextCursor").isNull()).isTrue();
    assertFieldError(
        mockMvc.perform(authedGet(exclusions(wanted) + "?cursor=x", cookie)),
        "cursor",
        "INVALID_FORMAT");
  }

  @Test
  void 삭제되는_매물을_동시에_빼면_오류_대신_없는_매물로_답한다() throws Exception {
    long property = listedProperty(owner, "매물");
    long wanted = condition(customer(owner, "고객"));
    jdbcTemplate.update("DELETE FROM property_offer WHERE property_id = ?", property);
    try (var worker = Executors.newSingleThreadExecutor();
        var remover = jdbcTemplate.getDataSource().getConnection()) {
      remover.setAutoCommit(false);
      try (var statement = remover.createStatement()) {
        statement.executeUpdate("DELETE FROM property WHERE id = " + property);
        var excluding = worker.submit(() -> exclude(wanted, property, "{}", cookie));
        assertThat(blocks(statement, excluding)).isTrue();
        remover.commit();
        assertError(excluding.get(20, TimeUnit.SECONDS), ErrorCode.RESOURCE_NOT_FOUND);
      } finally {
        remover.rollback();
        remover.setAutoCommit(true);
      }
    }
    assertThat(rows("SELECT count(*) FROM demand_match_exclusion")).isZero();
  }

  private static boolean blocks(Statement holder, Future<?> waiter) throws Exception {
    for (int i = 0; i < 400 && !waiter.isDone(); i++) {
      try (var blocked =
          holder.executeQuery(
              "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted"
                  + " AND pg_backend_pid() = ANY (pg_blocking_pids(pid)))")) {
        if (blocked.next() && blocked.getBoolean(1)) {
          return true;
        }
      }
      Thread.sleep(25);
    }
    return false;
  }

  @Test
  void 삭제되는_고객의_조건에서_동시에_빼면_오류_대신_없는_조건으로_답한다() throws Exception {
    long property = listedProperty(owner, "매물");
    long customer = customer(owner, "고객");
    long wanted = condition(customer);
    try (var worker = Executors.newSingleThreadExecutor();
        var remover = jdbcTemplate.getDataSource().getConnection()) {
      remover.setAutoCommit(false);
      try (var statement = remover.createStatement()) {
        statement.execute("SELECT id FROM customer WHERE id = " + customer + " FOR UPDATE");
        var excluding = worker.submit(() -> exclude(wanted, property, "{}", cookie));
        assertThat(blocks(statement, excluding)).isTrue();
        statement.executeUpdate("DELETE FROM customer_demand_condition WHERE id = " + wanted);
        statement.executeUpdate("DELETE FROM customer WHERE id = " + customer);
        remover.commit();
        assertError(excluding.get(20, TimeUnit.SECONDS), ErrorCode.RESOURCE_NOT_FOUND);
      } finally {
        remover.rollback();
        remover.setAutoCommit(true);
      }
    }
    assertThat(rows("SELECT count(*) FROM demand_match_exclusion")).isZero();
  }

  @Test
  void 잠금을_기다리는_사이에_고객이_다시_병합되면_새_최종_고객을_잠근_뒤에_뺀다() throws Exception {
    long property = listedProperty(owner, "매물");
    long merged = customer(owner, "합쳐진 고객");
    long middle = customer(owner, "중간 고객");
    long last = customer(owner, "마지막 고객");
    long wanted = condition(merged);
    mergeRow(middle, merged, owner.membership().getId());
    try (var worker = Executors.newSingleThreadExecutor();
        var merging = jdbcTemplate.getDataSource().getConnection();
        var editing = jdbcTemplate.getDataSource().getConnection()) {
      merging.setAutoCommit(false);
      editing.setAutoCommit(false);
      try (var merge = merging.createStatement();
          var edit = editing.createStatement()) {
        merge.execute("SELECT id FROM customer WHERE id = " + middle + " FOR NO KEY UPDATE");
        edit.execute("SELECT id FROM customer WHERE id = " + last + " FOR NO KEY UPDATE");
        var excluding = worker.submit(() -> exclude(wanted, property, "{}", cookie));
        assertThat(blocks(merge, excluding)).isTrue();
        merge.executeUpdate(
            "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
                + " executed_by_membership_id) VALUES ("
                + last
                + ", "
                + middle
                + ", "
                + owner.membership().getId()
                + ")");
        merging.commit();
        assertThat(blocks(edit, excluding)).isTrue();
        editing.commit();
        excluding
            .get(20, TimeUnit.SECONDS)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.excluded").value(true));
      } finally {
        merging.rollback();
        merging.setAutoCommit(true);
        editing.rollback();
        editing.setAutoCommit(true);
      }
    }
    assertThat(rows("SELECT count(*) FROM demand_match_exclusion")).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 잠금을_기다리는_사이에_고객이_처음_병합돼도_빼고_되돌릴_수_있다(boolean restoring) throws Exception {
    long property = listedProperty(owner, "매물");
    long merged = customer(owner, "합쳐질 고객");
    long primary = customer(owner, "대표 고객");
    long wanted = condition(merged);
    if (restoring) {
      exclude(wanted, property, "{}", cookie).andExpect(status().isOk());
    }
    try (var worker = Executors.newSingleThreadExecutor();
        var merging = jdbcTemplate.getDataSource().getConnection()) {
      merging.setAutoCommit(false);
      try (var merge = merging.createStatement()) {
        merge.executeUpdate(
            "UPDATE customer SET version = version + 1, updated_at = now() WHERE id IN ("
                + merged
                + ", "
                + primary
                + ")");
        var changing =
            worker.submit(
                () ->
                    restoring
                        ? restore(wanted, property, cookie)
                        : exclude(wanted, property, "{}", cookie));
        assertThat(blocks(merge, changing)).isTrue();
        merge.executeUpdate(
            "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
                + " executed_by_membership_id) VALUES ("
                + primary
                + ", "
                + merged
                + ", "
                + owner.membership().getId()
                + ")");
        merging.commit();
        changing
            .get(20, TimeUnit.SECONDS)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.excluded").value(!restoring));
      } finally {
        merging.rollback();
        merging.setAutoCommit(true);
      }
    }
    assertThat(rows("SELECT count(*) FROM demand_match_exclusion WHERE restored_at IS NULL"))
        .isEqualTo(restoring ? 0 : 1);
  }

  @Test
  void 다른_요청이_먼저_뺀_짝이면_오류_대신_먼저_뺀_기록으로_답한다() throws Exception {
    long property = listedProperty(owner, "매물");
    long wanted = condition(customer(owner, "고객"));
    try (var worker = Executors.newSingleThreadExecutor();
        var other = jdbcTemplate.getDataSource().getConnection()) {
      other.setAutoCommit(false);
      try (var statement = other.createStatement()) {
        statement.executeUpdate(
            "INSERT INTO demand_match_exclusion (office_id, demand_condition_id, property_id,"
                + " reason, excluded_at, excluded_by_membership_id) VALUES ("
                + owner.office().getId()
                + ", "
                + wanted
                + ", "
                + property
                + ", 'DUPLICATE', now(), "
                + owner.membership().getId()
                + ")");
        var excluding =
            worker.submit(() -> exclude(wanted, property, "{\"reason\":\"OTHER\"}", cookie));
        assertThat(blocks(statement, excluding)).isTrue();
        other.commit();
        excluding
            .get(20, TimeUnit.SECONDS)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.exclusion.reason").value("DUPLICATE"));
      } finally {
        other.rollback();
        other.setAutoCommit(true);
      }
    }
    assertThat(rows("SELECT count(*) FROM demand_match_exclusion")).isEqualTo(1);
  }

  @Test
  void 후보_매물에서도_뺀_매물은_빠지고_되돌리면_다시_나온다() throws Exception {
    long excluded = listedProperty(owner, "뺄 매물");
    long kept = listedProperty(owner, "남길 매물");
    long wanted = condition(customer(owner, "고객"));
    long other = condition(customer(owner, "다른 고객"));
    String candidates = "/candidate-properties";
    exclude(wanted, excluded, "{}", cookie).andExpect(status().isOk());

    assertThat(ids(read("/api/demand-conditions/" + wanted + candidates), "propertyId"))
        .containsExactly(kept);
    assertThat(ids(read("/api/demand-conditions/" + other + candidates), "propertyId"))
        .containsExactlyInAnyOrder(excluded, kept);

    restore(wanted, excluded, cookie).andExpect(status().isOk());
    assertThat(ids(read("/api/demand-conditions/" + wanted + candidates), "propertyId"))
        .containsExactlyInAnyOrder(excluded, kept);
  }

  @Test
  void 보관한_고객의_조건은_두_방향_모두_추천하지_않는다() throws Exception {
    long property = listedProperty(owner, "매물");
    long customer = customer(owner, "고객");
    long wanted = condition(customer);
    exclude(wanted, property, "{}", cookie).andExpect(status().isOk());
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", customer);

    for (String option : List.of("", "?includeExcluded=true")) {
      assertThat(read(propertiesOf(wanted) + option).get("items").size()).isZero();
      assertThat(read(customersOf(property) + option).get("items").size()).isZero();
    }
  }

  @Test
  void 보관한_고객의_후보_매물은_병합된_조건까지_비어_있고_복원하면_다시_나온다() throws Exception {
    long property = listedProperty(owner, "매물");
    long primary = customer(owner, "대표 고객");
    long merged = customer(owner, "합쳐진 고객");
    List<Long> conditions = List.of(condition(primary), condition(merged));
    mergeRow(primary, merged, owner.membership().getId());
    String archive = "UPDATE customer SET deleted_at = %s WHERE id = ?";

    jdbcTemplate.update(archive.formatted("now()"), primary);
    for (long wanted : conditions) {
      assertThat(
              read("/api/demand-conditions/" + wanted + "/candidate-properties")
                  .get("items")
                  .size())
          .isZero();
    }
    jdbcTemplate.update(archive.formatted("NULL"), primary);
    for (long wanted : conditions) {
      assertThat(
              ids(read("/api/demand-conditions/" + wanted + "/candidate-properties"), "propertyId"))
          .containsExactly(property);
    }
  }

  @Test
  void 동시에_빼고_되돌려도_오류가_없고_열린_기록은_하나를_넘지_않는다() throws Exception {
    long property = listedProperty(owner, "매물");
    long wanted = condition(customer(owner, "고객"));
    List<Callable<Integer>> calls = new ArrayList<>();
    for (int i = 0; i < 24; i++) {
      boolean excluding = i % 3 != 0;
      calls.add(
          () ->
              (excluding
                      ? exclude(wanted, property, "{}", cookie)
                      : restore(wanted, property, cookie))
                  .andReturn()
                  .getResponse()
                  .getStatus());
    }
    var pool = Executors.newFixedThreadPool(6);
    try {
      for (var result : pool.invokeAll(calls)) {
        assertThat(result.get()).isEqualTo(200);
      }
    } finally {
      pool.shutdownNow();
    }
    String open =
        "SELECT count(*) FROM demand_match_exclusion WHERE demand_condition_id = ?"
            + " AND restored_at IS NULL";
    long active = rows(open, wanted);
    assertThat(active).isBetween(0L, 1L);
    assertThat(ids(read(propertiesOf(wanted)), "propertyId")).hasSize(active == 1 ? 0 : 1);
    exclude(wanted, property, "{}", cookie).andExpect(status().isOk());
    assertThat(rows(open, wanted)).isEqualTo(1);
    restore(wanted, property, cookie).andExpect(status().isOk());
    assertThat(rows(open, wanted)).isZero();
  }

  @Test
  void 고객을_병합하고_조건을_고쳐도_제외가_남고_보관한_고객의_조건은_바꿀_수_없다() throws Exception {
    long property = listedProperty(owner, "매물");
    long other = listedProperty(owner, "다른 매물");
    long primary = customer(owner, "대표 고객");
    long merged = customer(owner, "합쳐질 고객");
    long wanted = condition(merged);
    exclude(wanted, property, "{}", cookie).andExpect(status().isOk());

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/demand-conditions/" + wanted,
                "{\"priceMax\":900000000}",
                cookie,
                customerVersion(merged)))
        .andExpect(status().isOk());
    assertThat(ids(read(propertiesOf(wanted)), "propertyId")).containsExactly(other);

    mergeRow(primary, merged, owner.membership().getId());
    assertThat(ids(read(propertiesOf(wanted)), "propertyId")).containsExactly(other);
    assertThat(read(customersOf(property)).get("items").size()).isZero();
    JsonNode shown = read(customersOf(property) + "?includeExcluded=true").get("items").get(0);
    assertThat(shown.get("customerId").longValue()).isEqualTo(primary);
    assertThat(shown.get("excluded").booleanValue()).isTrue();
    restore(wanted, property, cookie).andExpect(status().isOk());
    exclude(wanted, property, "{}", cookie).andExpect(status().isOk());

    archive(property);
    jdbcTemplate.update("UPDATE property SET deleted_at = NULL WHERE id = ?", property);
    assertThat(ids(read(propertiesOf(wanted)), "propertyId")).containsExactly(other);

    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", primary);
    assertError(exclude(wanted, other, "{}", cookie), ErrorCode.CUSTOMER_ARCHIVED);
    assertError(restore(wanted, property, cookie), ErrorCode.CUSTOMER_ARCHIVED);
  }

  @Test
  void 조건이나_매물을_지우면_함께_지워지고_사무소_삭제는_다른_사무소_기록을_남긴다() throws Exception {
    long property = listedProperty(owner, "매물");
    long removed = listedProperty(owner, "지울 매물");
    long customer = customer(owner, "고객");
    long wanted = condition(customer);
    long deleted = condition(customer);
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    long foreignProperty = listedProperty(stranger, "남의 매물");
    long foreignCondition = condition(customer(stranger, "남의 고객"));
    for (long[] pair : new long[][] {{wanted, property}, {wanted, removed}, {deleted, property}}) {
      exclude(pair[0], pair[1], "{}", cookie).andExpect(status().isOk());
    }
    exclude(foreignCondition, foreignProperty, "{}", cookieOf(stranger)).andExpect(status().isOk());

    jdbcTemplate.update("DELETE FROM customer_demand_condition WHERE id = ?", deleted);
    jdbcTemplate.update("DELETE FROM property_offer WHERE property_id = ?", removed);
    jdbcTemplate.update("DELETE FROM property WHERE id = ?", removed);
    String mine = "SELECT count(*) FROM demand_match_exclusion WHERE office_id = ?";
    assertThat(rows(mine, owner.office().getId())).isEqualTo(1);

    purger.execute(owner.office().getId(), Instant.now());

    assertThat(rows(mine, owner.office().getId())).isZero();
    assertThat(rows(mine, stranger.office().getId())).isEqualTo(1);
    assertThat(rows("SELECT count(*) FROM property WHERE id = ?", property)).isZero();
  }

  @Test
  void 볼_수_있는_역할만_자기_사무소_짝을_바꾸고_잘못된_입력은_400이다() throws Exception {
    long property = listedProperty(owner, "매물");
    long wanted = condition(customer(owner, "고객"));
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    Cookie foreign = cookieOf(stranger);
    long foreignProperty = listedProperty(stranger, "남의 매물");
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));

    for (var expected :
        List.of(
            java.util.Map.entry(deputy, ErrorCode.FORBIDDEN),
            java.util.Map.entry(foreign, ErrorCode.RESOURCE_NOT_FOUND))) {
      Cookie by = expected.getKey();
      assertError(exclude(wanted, property, "{}", by), expected.getValue());
      assertError(restore(wanted, property, by), expected.getValue());
      assertError(mockMvc.perform(authedGet(exclusions(wanted), by)), expected.getValue());
    }
    assertError(exclude(wanted, property, "{}", null), ErrorCode.UNAUTHENTICATED);
    assertError(restore(wanted, property, null), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(authedGet(exclusions(wanted), null)), ErrorCode.UNAUTHENTICATED);
    assertError(exclude(wanted, foreignProperty, "{}", cookie), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(restore(wanted, foreignProperty, cookie), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(exclude(wanted + 999_999, property, "{}", cookie), ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        exclude(wanted, property, "{\"reason\":\"직접 적은 사유\"}", cookie), "reason", "NOT_ALLOWED");
    assertError(exclude(wanted, property, "{\"memo\":\"x\"}", cookie), ErrorCode.INVALID_REQUEST);
    assertThat(rows("SELECT count(*) FROM demand_match_exclusion")).isZero();

    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    assertError(exclude(wanted, property, "{}", agentCookie), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(restore(wanted, property, agentCookie), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(authedGet(exclusions(wanted), agentCookie)), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(rows("SELECT count(*) FROM demand_match_exclusion")).isZero();
    long own = condition(customer(agent, "내 고객"));
    exclude(own, property, "{}", agentCookie).andExpect(status().isOk());
    for (String method : List.of("PUT", "DELETE")) {
      assertThat(
              OfficeWriteRestrictionInterceptor.isRestrictedPath(
                  method, exclusions(wanted) + "/" + property))
          .isTrue();
    }
  }

  @Test
  void 직원에게는_남의_고객의_뺀_짝을_보기를_골라도_주지_않는다() throws Exception {
    long property = listedProperty(owner, "매물");
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    long theirs = customer(owner, "남의 고객");
    long excluded = condition(theirs);
    long own = condition(customer(agent, "내 고객"));
    exclude(excluded, property, "{\"reason\":\"CUSTOMER_DECLINED\"}", cookie)
        .andExpect(status().isOk());
    exclude(own, property, "{}", agentCookie).andExpect(status().isOk());
    String all = customersOf(property) + "?includeExcluded=true";

    assertThat(ids(read(all), "conditionId")).containsExactly(own, excluded);
    assertThat(read(customersOf(property), agentCookie).get("items").size()).isZero();
    JsonNode seen = read(all, agentCookie);
    assertThat(ids(seen, "conditionId")).containsExactly(own);
    assertThat(seen.get("items").get(0).get("excluded").booleanValue()).isTrue();

    condition(theirs);
    JsonNode listed = read(all, agentCookie);
    assertThat(ids(listed, "customerId")).hasSize(2).contains(theirs);
    JsonNode hidden = item(listed, "customerId", theirs);
    for (String field : List.of("conditionId", "excluded", "exclusion")) {
      assertThat(hidden.get(field).isNull()).as(field).isTrue();
    }
  }

  @Test
  void 거래가_끝나거나_보류되면_보기를_골라도_나오지_않고_다시_열리면_뺀_기록이_이어진다() throws Exception {
    long property = listedProperty(owner, "매물");
    long wanted = condition(customer(owner, "고객"));
    exclude(wanted, property, "{}", cookie).andExpect(status().isOk());
    String forward = propertiesOf(wanted) + "?includeExcluded=true";
    String backward = customersOf(property) + "?includeExcluded=true";

    for (String closed : List.of("COMPLETED", "WITHDRAWN")) {
      jdbcTemplate.update(
          "UPDATE property_offer SET status = ? WHERE property_id = ?", closed, property);
      assertThat(read(forward).get("items").size()).as(closed).isZero();
      assertThat(read(backward).get("items").size()).as(closed).isZero();
      assertThat(read(backward).get("unavailableReason").asString()).isEqualTo("NO_OPEN_OFFER");
    }
    jdbcTemplate.update(
        "UPDATE property_offer SET status = 'AVAILABLE' WHERE property_id = ?", property);

    assertThat(read(propertiesOf(wanted)).get("items").size()).isZero();
    assertThat(read(customersOf(property)).get("items").size()).isZero();
    assertThat(item(read(forward), "propertyId", property).get("excluded").booleanValue()).isTrue();
    assertThat(item(read(backward), "conditionId", wanted).get("excluded").booleanValue()).isTrue();
  }

  @Test
  void 제외_기록을_읽는_시간도_조회_시간_제한에_들어간다() throws Exception {
    long property = listedProperty(owner, "매물");
    long wanted = condition(customer(owner, "고객"));
    for (String url : List.of(propertiesOf(wanted), customersOf(property))) {
      for (boolean includeExcluded : List.of(false, true)) {
        var result =
            HeldTable.during(
                jdbcTemplate.getDataSource(),
                "demand_match_exclusion",
                Duration.ofSeconds(8),
                () ->
                    mockMvc.perform(
                        authedGet(url + "?includeExcluded=" + includeExcluded, cookie)));
        assertError(result, ErrorCode.SERVICE_UNAVAILABLE);
      }
    }
  }
}
