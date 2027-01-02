package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.perf.SqlRecorder;
import com.sairo.be.perf.SqlRecordingConfiguration;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Tag("perf")
@IntegrationTest
@Import(SqlRecordingConfiguration.class)
@TestPropertySource(properties = "sairo.contract-list-slice-enabled=true")
class ContractSliceScaleTest extends ContractIntegrationTestBase {

  private static final int CONTRACTS = 200_000;
  private static final int PROPERTIES = 50_000;
  private static final int OFTEN = 15;
  private static final Path REPORT = Path.of("build/perf-results-contract-slice");

  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactions;

  private long small;
  private long none;

  private void seed() {
    List<Long> members = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      members.add(staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId());
    }
    small = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    none = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    String ids = members.toString().replace('[', '{').replace(']', '}');
    jdbcTemplate.update(
        "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
            + " managing_membership_id, registration_stage)"
            + " SELECT p.office_id, p.category_id, '시험 매물 ' || g, '가상시 시험구 가상로 ' || g,"
            + " p.occupancy_status, p.managing_membership_id, p.registration_stage"
            + " FROM property p, generate_series(1, ?) g WHERE p.id = ?",
        PROPERTIES,
        property);
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " seller_landlord_name, buyer_tenant_name, signed_date, sale_price,"
            + " balance_due_date, balance_due_date_pending_reason, contract_status, created_at)"
            + " SELECT ?, ids.first + g % ?, 'SALE',"
            + " CASE WHEN g % 40000 = 7 THEN ? WHEN g % 10 < 4 THEN ?"
            + " ELSE (CAST(? AS bigint[]))[1 + g % 20] END,"
            + " '가상매도' || g, '가상매수' || g,"
            + " CASE WHEN g % 10 <> 9 THEN current_date - (g * 7919 % 1825) END, 100000000,"
            + " CASE WHEN g % 5 <> 3 THEN current_date - (g * 7919 % 1825) + 40 END, '협의 중',"
            + " CASE WHEN g % 10 <> 9 THEN 'SIGNED' ELSE 'DRAFT' END,"
            + " now() - g * interval '13 minutes'"
            + " FROM generate_series(1, ?) g, (SELECT min(id) AS first FROM property"
            + " WHERE name LIKE '시험 매물 %') ids",
        officeId, PROPERTIES, small, ownerMembership, ids, CONTRACTS);
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name)"
            + " SELECT id, side, 1, CASE side WHEN 'BUYER_TENANT' THEN buyer_tenant_name"
            + " ELSE seller_landlord_name END"
            + " FROM contract, unnest(ARRAY['SELLER_LANDLORD', 'BUYER_TENANT']) side"
            + " WHERE office_id = ?",
        officeId);
  }

  private static String body(String criteria, String cursor) {
    return "{\"criteria\":{"
        + criteria
        + "}"
        + (cursor == null ? "" : ",\"cursor\":\"" + cursor + "\"")
        + "}";
  }

  private MvcResult send(String criteria, String cursor) throws Exception {
    return mockMvc
        .perform(jsonPostAs("/api/contracts/slice", body(criteria, cursor), ownerCookie))
        .andReturn();
  }

  private String cursorAfter(String criteria, int pages) throws Exception {
    String cursor = null;
    for (int i = 0; i < pages; i++) {
      MvcResult result = send(criteria, cursor);
      if (result.getResponse().getStatus() != 200) {
        return null;
      }
      JsonNode next = AuthFlowSupport.json(result).get("nextCursor");
      if (next == null || next.isNull()) {
        return cursor;
      }
      cursor = next.asString();
    }
    return cursor;
  }

  @Test
  void 큰_사무소의_계약_목록을_조건과_정렬별로_잰다() throws Exception {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              jdbcTemplate.execute("SET LOCAL statement_timeout = '900s'");
              seed();
            });
    for (String table : List.of("property", "contract", "contract_party")) {
      jdbcTemplate.execute("VACUUM ANALYZE " + table);
    }
    Map<String, String> filters = new LinkedHashMap<>();
    filters.put("none", "");
    filters.put("manager-large", ",\"managingMembershipId\":" + ownerMembership);
    filters.put("manager-small", ",\"managingMembershipId\":" + small);
    filters.put("manager-none", ",\"managingMembershipId\":" + none);
    filters.put(
        "month",
        ",\"signedFrom\":\""
            + today().minusDays(60)
            + "\",\"signedTo\":\""
            + today().minusDays(30)
            + "\"");
    filters.put(
        "old-month-small-manager",
        ",\"managingMembershipId\":"
            + small
            + ",\"balanceDueFrom\":\""
            + today().minusDays(1700)
            + "\",\"balanceDueTo\":\""
            + today().minusDays(1670)
            + "\"");
    filters.put("address", ",\"propertyAddress\":\"가상로 777\"");
    filters.put("party", ",\"partyName\":\"가상매수1999\"");
    filters.put("party-missing", ",\"partyName\":\"없는이름\"");
    StringBuilder rows =
        new StringBuilder("sort,filter,position,status,items,p50_ms,max_ms,queries\n");
    List<String> slow = new ArrayList<>();
    Files.createDirectories(REPORT.resolve("plans"));
    for (String sort :
        List.of(
            "createdAt,desc",
            "createdAt,asc",
            "signedDate,desc",
            "signedDate,asc",
            "balanceDueDate,desc",
            "balanceDueDate,asc")) {
      for (var filter : filters.entrySet()) {
        String criteria = "\"sort\":\"" + sort + "\"" + filter.getValue();
        for (String position : List.of("first", "deep")) {
          String cursor = position.equals("first") ? null : cursorAfter(criteria, 40);
          if (position.equals("deep") && cursor == null) {
            continue;
          }
          String name = sort.replace(',', '-') + "-" + filter.getKey() + "-" + position;
          SqlRecorder.Scenario scenario = SqlRecorder.begin(name);
          List<Double> times = new ArrayList<>();
          MvcResult last = null;
          for (int i = 0; i < OFTEN; i++) {
            long started = System.nanoTime();
            last = send(criteria, cursor);
            times.add((System.nanoTime() - started) / 1e6);
          }
          SqlRecorder.end();
          Collections.sort(times);
          int status = last.getResponse().getStatus();
          rows.append(
              String.format(
                  Locale.ROOT,
                  "\"%s\",%s,%s,%d,%d,%.1f,%.1f,%.1f%n",
                  sort,
                  filter.getKey(),
                  position,
                  status,
                  status == 200 ? AuthFlowSupport.json(last).get("items").size() : -1,
                  times.get(OFTEN / 2),
                  times.getLast(),
                  scenario.statementCount() / (double) OFTEN));
          if (status != 200 || times.getLast() > 1_000) {
            slow.add(name);
          }
          StringBuilder plans = new StringBuilder();
          for (SqlRecorder.Stat stat : scenario.byTotalTime()) {
            if (stat.sql.contains("FROM contract c") && SqlRecorder.explainable(stat.sql)) {
              plans.append(stat.sql).append("\n\n");
              SqlRecorder.explain(dataSource, stat)
                  .forEach(line -> plans.append(line).append('\n'));
              plans.append('\n');
            }
          }
          Files.writeString(REPORT.resolve("plans/" + name + ".txt"), plans.toString());
        }
      }
      Files.writeString(REPORT.resolve("contract-slice.csv"), rows.toString());
    }
    System.out.println(rows);
    assertThat(longValue("SELECT count(*) FROM contract WHERE office_id = ?", officeId))
        .isEqualTo(CONTRACTS);
    assertThat(slow).as("1초를 넘거나 실패한 조회").isEmpty();
  }
}
