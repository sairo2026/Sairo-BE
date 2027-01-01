package com.sairo.be.domain.home.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.home.repository.HomeSummaryRepository;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.VisitKey;
import com.sairo.be.global.support.SideReads;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class SideReadsPoolIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private DataSource dataSource;
  @Autowired private SideReads reads;
  @Autowired private HomeSummaryRepository repository;

  @Test
  void 남은_연결이_하나면_추가_연결을_기다리지_않고_차례로_읽는다() throws Exception {
    Thread beside =
        reads.run(
            scope -> {
              var started = new CountDownLatch(1);
              Supplier<Thread> side =
                  scope.beside(
                      () -> {
                        started.countDown();
                        return Thread.currentThread();
                      });
              await(started);
              return side.get();
            });
    assertThat(beside).isNotSameAs(Thread.currentThread());

    List<Thread> threads =
        withOneConnection(
            () ->
                reads.run(
                    scope -> {
                      var first = scope.beside(() -> oneRow());
                      var second = scope.beside(() -> oneRow());
                      var pool = pool().getHikariPoolMXBean();
                      assertThat(pool.getThreadsAwaitingConnection()).isZero();
                      assertThat(pool.getActiveConnections())
                          .isEqualTo(pool().getMaximumPoolSize());
                      return List.of(first.get(), second.get());
                    }));
    assertThat(threads).containsOnly(Thread.currentThread());
  }

  @Test
  void 나란히_읽든_차례로_읽든_응답이_같고_다른_사무소_자료는_섞이지_않는다() throws Exception {
    SelectionFixture mine = visitToday();
    SelectionFixture other = visitToday();
    long office = mine.base().owner().office().getId();
    long otherOffice = other.base().owner().office().getId();
    assertThat(office).isNotEqualTo(otherOffice);

    for (String path :
        List.of(
            "/api/home?todayVisitLimit=20",
            "/api/home/calendar?date=" + today() + "&visitLimit=20&visitOffset=0")) {
      for (SelectionFixture fixture : List.of(mine, other)) {
        JsonNode together = ok(authedGet(path, fixture.cookie()));
        JsonNode inTurn = withOneConnection(() -> ok(authedGet(path, fixture.cookie())));
        assertThat(inTurn).isEqualTo(together);
        JsonNode visits =
            together.get(path.contains("calendar") ? "visits" : "todayScheduledVisits");
        assertThat(visits).hasSize(1);
        assertThat(visits.get(0).get("coordinationId").longValue())
            .isEqualTo(fixture.coordinationId());
      }
    }

    for (SelectionFixture fixture : List.of(mine, other)) {
      JsonNode together = ok(lastPage(fixture.cookie()));
      assertThat(withOneConnection(() -> ok(lastPage(fixture.cookie())))).isEqualTo(together);
      assertThat(together.get("items")).isNotEmpty();
      for (JsonNode item : together.get("items")) {
        assertThat(
                jdbcTemplate.queryForObject(
                    "SELECT office_id FROM property WHERE id = ?",
                    Long.class,
                    item.get("propertyId").longValue()))
            .isEqualTo(fixture.base().owner().office().getId());
      }
    }

    List<VisitKey> keys =
        repository.scheduledVisitKeys(
            office, null, at(today(), "00:00"), at(today().plusDays(1), "00:00"), 20);
    assertThat(keys).hasSize(1);
    assertThat(repository.propertyLabels(office, keys)).hasSize(1);
    assertThat(repository.customerNames(office, keys)).hasSize(1);
    assertThat(repository.propertyLabels(otherOffice, keys)).isEmpty();
    assertThat(repository.customerNames(otherOffice, keys)).isEmpty();
  }

  @Test
  void 반씩_나눠_읽은_이름과_역할은_차례로_읽은_것과_같고_다른_사무소_것이_없다() throws Exception {
    SelectionFixture mine = visitToday();
    SelectionFixture other = visitToday();
    fill(mine, "가");
    fill(other, "나");

    for (SelectionFixture fixture : List.of(mine, other)) {
      long office = fixture.base().owner().office().getId();
      String mark = fixture == mine ? "가" : "나";

      JsonNode properties = ok(lastPage(fixture.cookie()));
      assertThat(withOneConnection(() -> ok(lastPage(fixture.cookie())))).isEqualTo(properties);
      int named = 0;
      for (JsonNode item : properties.get("items")) {
        long property = item.get("propertyId").longValue();
        assertThat(texts(item.get("ownerNames"))).isEqualTo(partyNames(office, property, "OWNER"));
        assertThat(texts(item.get("occupantNames")))
            .isEqualTo(partyNames(office, property, "OCCUPANT"));
        if (item.get("name").stringValue().startsWith("나눔 ")) {
          named++;
          assertThat(texts(item.get("ownerNames"))).hasSize(2).allMatch(n -> n.startsWith(mark));
          assertThat(texts(item.get("occupantNames"))).hasSize(1);
        }
      }
      assertThat(named).isGreaterThanOrEqualTo(10);

      JsonNode customers = ok(lastCustomers(fixture.cookie()));
      assertThat(withOneConnection(() -> ok(lastCustomers(fixture.cookie())))).isEqualTo(customers);
      assertThat(customers.get("items").size()).isGreaterThanOrEqualTo(12);
      Map<String, List<String>> roles = new HashMap<>();
      for (JsonNode item : customers.get("items")) {
        assertThat(item.get("officeId").longValue()).isEqualTo(office);
        roles.put(item.get("name").stringValue(), texts(item.get("roles")));
      }
      assertThat(roles.get(mark + "소유 2")).containsExactly("OWNER");
      assertThat(roles.get(mark + "희망")).containsExactly("DEMAND");
      assertThat(roles.get(mark + "대표")).containsExactly("DEMAND");
      assertThat(roles).doesNotContainKey(mark + "병합");
    }
  }

  private void fill(SelectionFixture fixture, String mark) throws Exception {
    long office = fixture.base().owner().office().getId();
    long membership = fixture.base().owner().membership().getId();
    long category = categoryIdOf("APARTMENT");
    long archived = insertCustomer(office, membership, mark + "보관");
    long occupant = insertCustomer(office, membership, mark + "점유");
    for (int n = 1; n <= 12; n++) {
      long property = createProperty(fixture.cookie(), "나눔 " + n, category);
      long owner = insertCustomer(office, membership, mark + "소유 " + n);
      linkOwnerOccupant(office, property, owner, "OWNER", "2026-01-01");
      linkOwnerOccupant(office, property, archived, "OWNER", "2026-02-01");
      linkOwnerOccupant(office, property, occupant, "OCCUPANT", "2026-01-01");
    }
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);
    demand(insertCustomer(office, membership, mark + "희망"));
    long primary = insertCustomer(office, membership, mark + "대표");
    long merged = insertCustomer(office, membership, mark + "병합");
    demand(merged);
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) VALUES (?, ?, ?)",
        primary,
        merged,
        membership);
  }

  private void demand(long customer) {
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        customer);
  }

  private List<String> partyNames(long office, long property, String role) {
    return jdbcTemplate.queryForList(
        "SELECT cu.name FROM property_owner_occupant oo JOIN customer cu ON cu.id = oo.customer_id"
            + " AND cu.office_id = oo.office_id WHERE oo.office_id = ? AND oo.property_id = ?"
            + " AND oo.role = ? AND oo.start_date <= current_date"
            + " AND (oo.end_date IS NULL OR oo.end_date >= current_date)"
            + " ORDER BY oo.start_date DESC, oo.id",
        String.class,
        office,
        property,
        role);
  }

  private static List<String> texts(JsonNode values) {
    List<String> texts = new ArrayList<>();
    values.forEach(value -> texts.add(value.stringValue()));
    return texts;
  }

  private MockHttpServletRequestBuilder lastCustomers(Cookie cookie) {
    return jsonPostAs("/api/customers/slice", "{\"criteria\":{},\"edge\":\"LAST\"}", cookie);
  }

  private SelectionFixture visitToday() throws Exception {
    SelectionFixture fixture = confirmed();
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        Timestamp.from(at(today(), "12:00")),
        Timestamp.from(at(today(), "12:30")),
        scheduledItem(fixture.coordinationId()));
    return fixture;
  }

  private MockHttpServletRequestBuilder lastPage(Cookie cookie) {
    return jsonPostAs("/api/properties/slice", "{\"criteria\":{},\"edge\":\"LAST\"}", cookie);
  }

  private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private Thread oneRow() {
    jdbcTemplate.queryForObject("SELECT 1", Integer.class);
    return Thread.currentThread();
  }

  private HikariDataSource pool() {
    try {
      return dataSource.unwrap(HikariDataSource.class);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private <T> T withOneConnection(Callable<T> work) throws Exception {
    Deque<Connection> held = new ArrayDeque<>();
    try {
      while (held.size() < pool().getMaximumPoolSize() - 1) {
        held.push(dataSource.getConnection());
      }
      return work.call();
    } finally {
      for (Connection connection : held) {
        connection.close();
      }
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
