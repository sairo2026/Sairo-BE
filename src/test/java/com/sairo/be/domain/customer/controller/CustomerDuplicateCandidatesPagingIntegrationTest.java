package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CustomerDuplicateCandidatesPagingIntegrationTest extends CustomerIntegrationTestBase {

  private static final String URL = "/api/customers/duplicate-candidates";
  private static final String BODY = "{\"name\":\"중복후보\",\"phone\":\"010-6666-7777\"}";

  private TestData.Staff owner;
  private Cookie cookie;

  @BeforeEach
  void setUp() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    insertDuplicates(owner, 27);
  }

  private void insertDuplicates(TestData.Staff staff, int count) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, phone, managing_membership_id, data_source,"
            + " data_purpose, retention_until) SELECT ?, '중복후보', '010-6666-7777', ?, '직접 입력',"
            + " '상담', now() + interval '1 year' FROM generate_series(1, ?)",
        staff.office().getId(),
        staff.membership().getId(),
        count);
  }

  private MockHttpServletRequestBuilder getWith(Cookie who, String... params) {
    MockHttpServletRequestBuilder builder =
        authedGet(URL, who).param("name", "중복후보").param("phone", "01066667777");
    for (int i = 0; i < params.length; i += 2) {
      builder.param(params[i], params[i + 1]);
    }
    return builder;
  }

  private MockHttpServletRequestBuilder postWith(Cookie who, String body, String... params) {
    MockHttpServletRequestBuilder builder = jsonPostAs(URL, body, who);
    for (int i = 0; i < params.length; i += 2) {
      builder.param(params[i], params[i + 1]);
    }
    return builder;
  }

  private static List<Long> ids(JsonNode body) {
    List<Long> ids = new ArrayList<>();
    body.get("items").forEach(item -> ids.add(item.get("customerId").longValue()));
    return ids;
  }

  @Test
  void page와_size가_없으면_기존처럼_후보를_전부_주고_쪽_필드가_없다() throws Exception {
    for (var request : List.of(getWith(cookie), postWith(cookie, BODY))) {
      JsonNode body =
          AuthFlowSupport.json(
              mockMvc
                  .perform(request)
                  .andExpect(status().isOk())
                  .andExpect(jsonPath("$.items.length()").value(27))
                  .andExpect(jsonPath("$.page").doesNotExist())
                  .andExpect(jsonPath("$.size").doesNotExist())
                  .andExpect(jsonPath("$.totalElements").doesNotExist())
                  .andExpect(jsonPath("$.hasNext").doesNotExist())
                  .andReturn());
      assertThat(body.propertyNames()).containsExactly("items");
    }
  }

  @Test
  void 쪽을_보내면_고객_번호순으로_나누고_총_건수와_다음_쪽_여부를_준다() throws Exception {
    JsonNode all = AuthFlowSupport.json(mockMvc.perform(getWith(cookie)).andReturn());
    JsonNode first =
        AuthFlowSupport.json(
            mockMvc
                .perform(getWith(cookie, "page", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(25))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(25))
                .andExpect(jsonPath("$.totalElements").value(27))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andReturn());
    JsonNode second =
        AuthFlowSupport.json(
            mockMvc
                .perform(postWith(cookie, BODY, "page", "1", "size", "25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.totalElements").value(27))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andReturn());
    List<Long> paged = new ArrayList<>(ids(first));
    paged.addAll(ids(second));
    assertThat(paged).containsExactlyElementsOf(ids(all)).doesNotHaveDuplicates().isSorted();
    mockMvc
        .perform(getWith(cookie, "size", "100"))
        .andExpect(jsonPath("$.items.length()").value(27))
        .andExpect(jsonPath("$.size").value(100))
        .andExpect(jsonPath("$.hasNext").value(false));
    mockMvc
        .perform(getWith(cookie, "page", "2"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0))
        .andExpect(jsonPath("$.totalElements").value(27))
        .andExpect(jsonPath("$.hasNext").value(false));
  }

  @Test
  void 제외_고객은_쪽_나누기_전에_빠지고_총_건수에도_세지_않는다() throws Exception {
    JsonNode all = AuthFlowSupport.json(mockMvc.perform(getWith(cookie)).andReturn());
    long self = ids(all).get(0);
    String body =
        "{\"name\":\"중복후보\",\"phone\":\"010-6666-7777\",\"excludeCustomerId\":" + self + "}";
    JsonNode paged =
        AuthFlowSupport.json(
            mockMvc
                .perform(postWith(cookie, body, "page", "0"))
                .andExpect(jsonPath("$.items.length()").value(25))
                .andExpect(jsonPath("$.totalElements").value(26))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andReturn());
    assertThat(ids(paged)).doesNotContain(self);
    mockMvc
        .perform(postWith(cookie, body, "page", "1"))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.hasNext").value(false));
  }

  @Test
  void 다른_사무소의_같은_이름_전화번호는_세지_않는다() throws Exception {
    var other = newStaff(OfficeMembershipRole.OWNER);
    insertDuplicates(other, 3);
    mockMvc.perform(getWith(cookie, "page", "0")).andExpect(jsonPath("$.totalElements").value(27));
    mockMvc
        .perform(getWith(cookieOf(other), "page", "0"))
        .andExpect(jsonPath("$.totalElements").value(3))
        .andExpect(jsonPath("$.items.length()").value(3))
        .andExpect(jsonPath("$.hasNext").value(false));
  }

  @Test
  void 잘못된_쪽_값과_권한_없는_호출과_누락된_조건을_거절한다() throws Exception {
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    assertFieldError(mockMvc.perform(getWith(cookie, "size", "10")), "size", "NOT_ALLOWED");
    assertFieldError(mockMvc.perform(getWith(cookie, "page", "-1")), "page", "OUT_OF_RANGE");
    assertFieldError(mockMvc.perform(postWith(cookie, BODY, "size", "30")), "size", "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(authedGet(URL, cookie).param("name", "중복후보").param("page", "0")),
        "phone",
        "REQUIRED");
    assertError(mockMvc.perform(getWith(cookieOf(deputy), "page", "0")), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(getWith(null, "page", "0")), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 정수_상한을_넘는_오프셋의_쪽은_빈_쪽과_전체_건수를_준다() throws Exception {
    mockMvc
        .perform(getWith(cookie, "page", "21474837", "size", "100"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0))
        .andExpect(jsonPath("$.totalElements").value(27))
        .andExpect(jsonPath("$.hasNext").value(false));
    mockMvc
        .perform(postWith(cookie, BODY, "page", "2147483647", "size", "100"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0))
        .andExpect(jsonPath("$.totalElements").value(27));
  }
}
