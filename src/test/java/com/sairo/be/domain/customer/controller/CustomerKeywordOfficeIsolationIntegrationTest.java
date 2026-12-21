package com.sairo.be.domain.customer.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CustomerKeywordOfficeIsolationIntegrationTest extends CustomerIntegrationTestBase {

  private static final String MIXED_KEYWORD = "여정계약매물jcuu3";

  @Test
  void 숫자가_섞인_검색어는_자기_사무소_연락처만_찾고_다른_사무소_고객과_매물은_돌려주지_않는다() throws Exception {
    var ownerA = newStaff(OfficeMembershipRole.OWNER);
    var ownerB = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookieA = cookieOf(ownerA);
    Cookie cookieB = cookieOf(ownerB);
    long customerA =
        createCustomer(cookieA, "여정 대상 고객", "010-3333-0000", ownerA.membership().getId());
    long propertyA = createProperty(cookieA, MIXED_KEYWORD, categoryIdOf("APARTMENT"));
    long customerBWithDigit =
        createCustomer(cookieB, "비 사무소 고객", "010-5555-3333", ownerB.membership().getId());
    createCustomer(cookieB, "비 사무소 무관", "010-5555-6666", ownerB.membership().getId());

    for (String keyword : List.of(MIXED_KEYWORD, "여정33", "여정3333")) {
      assertOnlyOwn(keyword, cookieB, customerBWithDigit);
      assertOnlyOwn(keyword, cookieA, customerA);
      assertThat(propertyIds(getList("/api/properties", keyword, null, cookieB)))
          .as(keyword)
          .isEmpty();
    }
    for (String keyword : List.of("여정계약매물jcuu", "여정 대상")) {
      assertThat(customerIds(getList("/api/customers", keyword, null, cookieB)))
          .as(keyword)
          .isEmpty();
      assertThat(customerIds(postSlice(keyword, cookieB))).as(keyword).isEmpty();
      assertThat(count(keyword, ",\"limit\":10000", cookieB).get("totalElements").asLong())
          .as(keyword)
          .isZero();
    }
    assertThat(customerIds(getList("/api/customers", "여정 대상", null, cookieA)))
        .containsExactly(customerA);
    assertThat(propertyIds(getList("/api/properties", "여정계약매물jcuu", null, cookieB))).isEmpty();
    assertThat(propertyIds(getList("/api/properties", MIXED_KEYWORD, null, cookieA)))
        .containsExactly(propertyA);
  }

  private void assertOnlyOwn(String keyword, Cookie cookie, long own) throws Exception {
    assertThat(customerIds(getList("/api/customers", keyword, null, cookie)))
        .as(keyword)
        .containsExactly(own);
    assertThat(customerIds(getList("/api/customers", keyword, "OTHER", cookie)))
        .as(keyword + " OTHER")
        .containsExactly(own);
    assertThat(customerIds(postSlice(keyword, cookie))).as(keyword).containsExactly(own);
    assertThat(count(keyword, "", cookie).get("totalElements").asLong()).as(keyword).isEqualTo(1);
    assertThat(count(keyword, "", cookie).get("countedAt").isNull()).as(keyword).isFalse();
    assertThat(count(keyword, ",\"limit\":10000", cookie).get("totalElements").asLong())
        .as(keyword)
        .isEqualTo(1);
  }

  private JsonNode getList(String path, String keyword, String role, Cookie cookie)
      throws Exception {
    var request = get(path).cookie(cookie).param("keyword", keyword);
    if (role != null) {
      request.param("role", role);
    }
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private JsonNode postSlice(String keyword, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/customers/slice",
                    "{\"criteria\":{\"keyword\":\"" + keyword + "\"},\"page\":0,\"size\":25}",
                    cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private JsonNode count(String keyword, String limit, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/customers/count",
                    "{\"criteria\":{\"keyword\":\"" + keyword + "\"}" + limit + "}",
                    cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private static List<Long> customerIds(JsonNode page) {
    return ids(page, "customerId");
  }

  private static List<Long> propertyIds(JsonNode page) {
    return ids(page, "propertyId");
  }

  private static List<Long> ids(JsonNode page, String field) {
    List<Long> ids = new ArrayList<>();
    page.get("items").forEach(item -> ids.add(item.get(field).asLong()));
    return ids;
  }
}
