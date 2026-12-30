package com.sairo.be.domain.customer.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.customer.dto.response.FieldSearchResponse;
import com.sairo.be.domain.customer.dto.response.LinkedPersonResponse;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.DemandMatchRepository;
import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class FieldSearchArchiveIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private PropertyReadRepository propertyRepository;
  @Autowired private CustomerReadRepository customerRepository;
  @Autowired private DemandMatchRepository matchRepository;
  @Autowired private LinkedPeople linkedPeople;
  @Autowired private RequestRateLimiter rateLimiter;
  @Autowired private Clock clock;
  @Autowired private TimedReads timedReads;

  private TestData.Staff owner;
  private long manager;
  private long gone;
  private long kept;
  private long goneCustomer;
  private long keptCustomer;
  private long goneContract;
  private long keptContract;

  @BeforeEach
  void setUp() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    manager = owner.membership().getId();
    Cookie cookie = cookieOf(owner);
    gone = property("묶음집 하나");
    kept = property("묶음집 둘");
    goneCustomer = createCustomer(cookie, "묶음집 주인 하나", null, manager);
    keptCustomer = createCustomer(cookie, "묶음집 주인 둘", null, manager);
    link(gone, goneCustomer);
    link(kept, keptCustomer);
    goneContract = contract(gone);
    keptContract = contract(kept);
  }

  private long property(String name) {
    return inserted(
        "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
            + " registration_stage, managing_membership_id)"
            + " VALUES (?, ?, ?, '서울 마포구 1', 'VACANT', 'ACTIVE', ?) RETURNING id",
        owner.office().getId(),
        categoryIdOf("OFFICETEL"),
        name,
        manager);
  }

  private void link(long property, long customer) {
    jdbcTemplate.update(
        "INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role,"
            + " start_date) VALUES (?, ?, ?, 'OWNER', '2024-01-01')",
        owner.office().getId(),
        property,
        customer);
  }

  private long contract(long property) {
    return inserted(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
            + " balance_due_date, sale_price) VALUES (?, ?, 'SALE', ?, 'ENDED', '갑', '을',"
            + " '2026-01-01', '2026-02-01', 1) RETURNING id",
        owner.office().getId(),
        property,
        manager);
  }

  private long inserted(String sql, Object... values) {
    Long id = jdbcTemplate.queryForObject(sql, Long.class, values);
    return id == null ? -1 : id;
  }

  private void archiveNow(String table, long id) {
    try (var connection = jdbcTemplate.getDataSource().getConnection();
        var statement = connection.createStatement()) {
      statement.executeUpdate("UPDATE " + table + " SET deleted_at = now() WHERE id = " + id);
    } catch (SQLException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private FieldSearchResponse search(Runnable afterProperties, Runnable afterCustomers) {
    return search(afterProperties, afterCustomers, () -> {});
  }

  private FieldSearchResponse search(
      Runnable afterProperties, Runnable afterCustomers, Runnable afterContracts) {
    return search("묶음집", afterProperties, afterCustomers, afterContracts);
  }

  private FieldSearchResponse search(
      String query, Runnable afterProperties, Runnable afterCustomers, Runnable afterContracts) {
    var details =
        new FieldSearchRepository(JdbcClient.create(jdbcTemplate)) {
          @Override
          public List<ContractRow> findContracts(
              long officeId,
              long membershipId,
              Collection<Long> propertyIds,
              String partyName,
              String phonePattern,
              int limit) {
            var found =
                super.findContracts(
                    officeId, membershipId, propertyIds, partyName, phonePattern, limit);
            afterContracts.run();
            return found;
          }
        };
    var matches =
        new DemandMatchRepository(JdbcClient.create(jdbcTemplate)) {
          private boolean called;

          @Override
          public Map<Long, FinalCustomer> findActiveFinalCustomers(
              long officeId, Collection<Long> customerIds) {
            if (!called) {
              called = true;
              afterProperties.run();
            }
            return super.findActiveFinalCustomers(officeId, customerIds);
          }
        };
    var properties =
        new PropertyReadRepository(JdbcClient.create(jdbcTemplate)) {
          @Override
          public Map<Long, CoverPhotoRow> findCoverPhotos(Collection<Long> propertyIds) {
            afterCustomers.run();
            return super.findCoverPhotos(propertyIds);
          }
        };
    return new FieldSearchService(
            properties,
            customerRepository,
            details,
            matches,
            linkedPeople,
            rateLimiter,
            clock,
            timedReads,
            10_000)
        .search(owner.principal(), query);
  }

  private static List<Long> properties(FieldSearchResponse response) {
    return response.properties().stream().map(FieldSearchResponse.PropertyHit::propertyId).toList();
  }

  private static List<Long> customers(FieldSearchResponse response) {
    return response.customers().stream().map(FieldSearchResponse.CustomerHit::customerId).toList();
  }

  private static List<Long> contracts(FieldSearchResponse response) {
    return response.contracts().stream().map(FieldSearchResponse.ContractHit::contractId).toList();
  }

  @Test
  void 찾는_사이에_보관한_매물은_매물과_계약과_연결에서_모두_빠진다() {
    var before = search(() -> {}, () -> {});
    assertThat(before.incomplete()).isFalse();
    assertThat(properties(before)).containsExactlyInAnyOrder(gone, kept);
    assertThat(contracts(before)).containsExactlyInAnyOrder(goneContract, keptContract);

    var found = search(() -> archiveNow("property", gone), () -> {});
    assertThat(found.incomplete()).isFalse();
    assertThat(properties(found)).containsExactly(kept);
    assertThat(contracts(found)).containsExactly(keptContract);
    assertThat(customers(found)).containsExactlyInAnyOrder(goneCustomer, keptCustomer);
    found
        .customers()
        .forEach(
            hit ->
                assertThat(hit.properties())
                    .extracting(FieldSearchResponse.LinkedProperty::propertyId)
                    .doesNotContain(gone));
  }

  @Test
  void 상세를_읽는_사이에_보관한_매물의_계약은_빠진다() {
    var found = search(() -> {}, () -> archiveNow("property", gone));
    assertGone(found);
  }

  @Test
  void 응답을_만들기_직전에_보관한_매물도_카드와_사람과_연결과_계약에서_모두_빠진다() {
    assertGone(search(() -> {}, () -> {}, () -> archiveNow("property", gone)));
  }

  @Test
  void 연결을_잘라_읽은_뒤_매물이_빠지면_불완전하다고_알린다() {
    for (int i = 0; i < 5; i++) {
      link(property("연결 " + i), goneCustomer);
    }
    jdbcTemplate.update(
        "UPDATE customer SET secondary_phone = '010-2222-7777' WHERE id = ?", goneCustomer);
    var before = search("7777", () -> {}, () -> {}, () -> {});
    assertThat(before.incomplete()).isFalse();
    assertThat(properties(before)).isEmpty();
    assertThat(customers(before)).containsExactly(goneCustomer);

    var found = search("7777", () -> {}, () -> {}, () -> archiveNow("property", gone));
    assertThat(found.incomplete()).isTrue();
    assertThat(properties(found)).isEmpty();
    assertThat(found.customers())
        .filteredOn(hit -> hit.customerId() == goneCustomer)
        .flatExtracting(FieldSearchResponse.CustomerHit::properties)
        .hasSize(4)
        .extracting(FieldSearchResponse.LinkedProperty::propertyId)
        .doesNotContain(gone);
  }

  @Test
  void 빠진_매물의_계약이_많아도_남은_매물의_계약은_준다() {
    for (int i = 0; i < 10; i++) {
      contract(gone);
    }
    var found = search(() -> {}, () -> {}, () -> archiveNow("property", gone));
    assertThat(contracts(found)).containsExactly(keptContract);
    assertThat(found.incomplete()).isTrue();
  }

  private void assertGone(FieldSearchResponse found) {
    assertThat(found.incomplete()).isTrue();
    assertThat(properties(found)).containsExactly(kept);
    assertThat(contracts(found)).containsExactly(keptContract);
    assertThat(found.properties())
        .flatExtracting(FieldSearchResponse.PropertyHit::people)
        .extracting(LinkedPersonResponse::customerId)
        .containsExactly(keptCustomer);
    assertThat(customers(found)).containsExactlyInAnyOrder(goneCustomer, keptCustomer);
    assertThat(found.customers())
        .flatExtracting(FieldSearchResponse.CustomerHit::properties)
        .extracting(FieldSearchResponse.LinkedProperty::propertyId)
        .containsExactly(kept);
  }

  @Test
  void 찾는_사이에_보관한_고객은_고객과_매물의_사람에서_모두_빠진다() {
    var found = search(() -> {}, () -> archiveNow("customer", goneCustomer));
    assertThat(found.incomplete()).isFalse();
    assertThat(customers(found)).containsExactly(keptCustomer);
    assertThat(found.properties())
        .flatExtracting(FieldSearchResponse.PropertyHit::people)
        .extracting(LinkedPersonResponse::customerId)
        .containsExactly(keptCustomer);
  }
}
