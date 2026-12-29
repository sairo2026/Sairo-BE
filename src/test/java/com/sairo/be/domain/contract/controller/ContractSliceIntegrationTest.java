package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ContractSliceIntegrationTest extends ContractIntegrationTestBase {

  private static final String URL = "/api/contracts/slice";

  private ResultActions request(String criteria, String cursor, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            URL,
            "{\"criteria\":{"
                + criteria
                + "}"
                + (cursor == null ? "" : ",\"cursor\":\"" + cursor + "\"")
                + "}",
            cookie));
  }

  private JsonNode slice(String criteria, String cursor, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        request(criteria, cursor, cookie)
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn());
  }

  private static List<Long> ids(JsonNode page) {
    List<Long> ids = new ArrayList<>();
    page.get("items").forEach(item -> ids.add(item.get("contractId").longValue()));
    return ids;
  }

  private List<Long> ids(String criteria) throws Exception {
    return ids(slice(criteria, null, ownerCookie));
  }

  private long insert(long manager, LocalDate signed, LocalDate balance, int minutesAgo) {
    return longValue(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " seller_landlord_name, buyer_tenant_name, signed_date, sale_price,"
            + " balance_due_date, balance_due_date_pending_reason, contract_status, created_at)"
            + " VALUES (?, ?, 'SALE', ?, '박매도', '정매수', ?::date, 100000000, ?::date, '협의 중', ?,"
            + " now() - ? * interval '1 minute') RETURNING id",
        officeId,
        property,
        manager,
        signed == null ? null : signed.toString(),
        balance == null ? null : balance.toString(),
        signed == null ? "DRAFT" : "SIGNED",
        minutesAgo);
  }

  @Test
  void 기본은_등록_최신순이고_날짜로_정렬하면_날짜가_없는_계약이_양쪽_방향_모두_맨_뒤다() throws Exception {
    LocalDate day = LocalDate.of(2026, 5, 10);
    long early = insert(ownerMembership, day, day.plusDays(40), 1);
    long late = insert(ownerMembership, day.plusDays(9), day.plusDays(20), 2);
    long same = insert(ownerMembership, day.plusDays(9), null, 3);
    long draft = insert(ownerMembership, null, null, 4);

    assertThat(ids("")).containsExactly(early, late, same, draft);
    assertThat(ids("")).isEqualTo(ids(getJson("/api/contracts", ownerCookie)));
    assertThat(ids("\"sort\":\"createdAt,asc\"")).containsExactly(draft, same, late, early);
    assertThat(ids("\"sort\":\"signedDate,desc\"")).containsExactly(same, late, early, draft);
    assertThat(ids("\"sort\":\"signedDate,asc\"")).containsExactly(early, same, late, draft);
    assertThat(ids("\"sort\":\"balanceDueDate,asc\"")).containsExactly(late, early, draft, same);
    assertThat(ids("\"sort\":\"balanceDueDate,desc\"")).containsExactly(early, late, draft, same);

    JsonNode items = slice("\"sort\":\"balanceDueDate\"", null, ownerCookie).get("items");
    assertThat(items.get(0).get("balanceDueDate").asString())
        .isEqualTo(day.plusDays(20).toString());
    assertThat(items.get(3).get("balanceDueDate").isNull()).isTrue();
    assertThat(items.get(0).get("managingMembershipId").longValue()).isEqualTo(ownerMembership);
  }

  @Test
  void 담당자와_체결일_잔금일_범위를_함께_적용하고_다른_사무소_계약은_나오지_않는다() throws Exception {
    long agent = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    LocalDate day = LocalDate.of(2026, 6, 1);
    long mine = insert(ownerMembership, day, day.plusDays(30), 1);
    long theirs = insert(agent, day, day.plusDays(31), 2);
    long undated = insert(agent, day.plusDays(1), null, 3);
    insert(agent, null, null, 4);

    assertThat(ids("\"managingMembershipId\":" + ownerMembership)).containsExactly(mine);
    assertThat(ids("\"signedFrom\":\"2026-06-01\",\"signedTo\":\"2026-06-01\""))
        .containsExactly(mine, theirs);
    assertThat(ids("\"signedFrom\":\"2026-06-02\"")).containsExactly(undated);
    assertThat(ids("\"balanceDueTo\":\"2026-07-01\",\"sort\":\"balanceDueDate,desc\""))
        .containsExactly(mine);
    assertThat(ids("\"balanceDueFrom\":\"2026-06-01\",\"sort\":\"signedDate,desc\""))
        .containsExactly(theirs, mine);
    assertThat(
            ids(
                "\"managingMembershipId\":"
                    + agent
                    + ",\"signedTo\":\"2026-06-30\",\"balanceDueFrom\":\"2026-07-02\""))
        .containsExactly(theirs);

    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    assertThat(ids(slice("\"managingMembershipId\":" + ownerMembership, null, other))).isEmpty();
  }

  @Test
  void 커서로_앞뒤를_이어_읽으면_날짜_없는_계약까지_빠지거나_겹치지_않는다() throws Exception {
    LocalDate day = LocalDate.of(2026, 3, 1);
    for (int i = 0; i < 60; i++) {
      insert(ownerMembership, i % 2 == 0 ? day.plusDays(i / 6) : null, day.plusDays(i % 7), i);
    }
    for (String sort :
        List.of(
            "createdAt,desc",
            "createdAt,asc",
            "signedDate,desc",
            "signedDate,asc",
            "balanceDueDate,desc",
            "balanceDueDate,asc")) {
      String criteria = "\"sort\":\"" + sort + "\"";
      JsonNode first = slice(criteria, null, ownerCookie);
      assertThat(first.get("hasPrevious").booleanValue()).isFalse();
      assertThat(first.get("prevCursor").isNull()).isTrue();
      JsonNode second = slice(criteria, first.get("nextCursor").asString(), ownerCookie);
      JsonNode third = slice(criteria, second.get("nextCursor").asString(), ownerCookie);
      assertThat(third.get("hasNext").booleanValue()).isFalse();
      assertThat(third.get("nextCursor").isNull()).isTrue();
      List<Long> all = Stream.of(first, second, third).flatMap(page -> ids(page).stream()).toList();
      assertThat(all).as(sort).hasSize(60).doesNotHaveDuplicates();

      JsonNode back = slice(criteria, third.get("prevCursor").asString(), ownerCookie);
      assertThat(ids(back)).as(sort).isEqualTo(ids(second));
      JsonNode start = slice(criteria, back.get("prevCursor").asString(), ownerCookie);
      assertThat(ids(start)).as(sort).isEqualTo(ids(first));
      assertThat(start.get("hasPrevious").booleanValue()).isFalse();
    }
  }

  @Test
  void 잘못된_정렬_날짜_범위_커서는_어느_항목인지_알린다() throws Exception {
    insert(ownerMembership, LocalDate.of(2026, 3, 1), null, 1);
    assertFieldError(request("\"sort\":\"memo,desc\"", null, ownerCookie), "sort", "NOT_ALLOWED");
    assertFieldError(
        request("\"signedFrom\":\"2026-13-01\"", null, ownerCookie),
        "signedFrom",
        "INVALID_FORMAT");
    assertFieldError(
        request("\"signedFrom\":\"2026-03-02\",\"signedTo\":\"2026-03-01\"", null, ownerCookie),
        "signedTo",
        "OUT_OF_RANGE");
    assertFieldError(
        request(
            "\"balanceDueFrom\":\"2026-03-02\",\"balanceDueTo\":\"2026-03-01\"", null, ownerCookie),
        "balanceDueTo",
        "OUT_OF_RANGE");
    assertFieldError(request("", "nope", ownerCookie), "cursor", "INVALID_FORMAT");
    assertFieldError(
        request("\"sort\":\"signedDate,desc\"", "1.A.created_at.D.0.1", ownerCookie),
        "cursor",
        "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(jsonPostAs(URL, "{\"criteria\":{},\"size\":20}", ownerCookie)),
        "size",
        "NOT_ALLOWED");
  }

  @Test
  void 중개보조원은_볼_수_없고_기존_목록_응답에는_새_필드가_없다() throws Exception {
    insert(ownerMembership, LocalDate.of(2026, 3, 1), null, 1);
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    request("", null, deputy).andExpect(status().isForbidden());
    assertThat(getJson("/api/contracts", ownerCookie).get("items").get(0).has("balanceDueDate"))
        .isFalse();
  }
}
