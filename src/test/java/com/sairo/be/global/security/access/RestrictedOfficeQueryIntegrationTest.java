package com.sairo.be.global.security.access;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TermsFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class RestrictedOfficeQueryIntegrationTest extends CustomerIntegrationTestBase {

  private static final String ADDRESS = "서울시 시험구 제한로 1";
  private static final String FIELD_SEARCH = "/api/field-search";
  private static final String BUILDINGS = "/api/property-buildings/slice";
  private static final String UNITS = "/api/property-buildings/units";
  private static final String FIELD_SEARCH_BODY = "{\"query\":\"제한시험매물\"}";
  private static final String UNITS_BODY = "{\"address\":\"" + ADDRESS + "\"}";
  private static final List<String> EXISTING_GETS =
      List.of("/api/properties", "/api/customers", "/api/tasks");
  private static final Map<String, String> EXISTING_POSTS =
      Map.of(
          "/api/properties/slice", "{\"criteria\":{}}",
          "/api/properties/search", "{\"criteria\":{}}",
          "/api/customers/slice", "{\"criteria\":{}}");

  private TestData.Staff owner;
  private Cookie cookie;
  private long office;
  private long property;

  @BeforeEach
  void setUp() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    office = owner.office().getId();
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO property (office_id, category_id, name, address, address_detail,"
                + " occupancy_status, registration_stage)"
                + " VALUES (?, ?, '제한시험매물', ?, '101동 202호', 'VACANT', 'DRAFT') RETURNING id",
            Long.class,
            office,
            categoryIdOf("OFFICETEL"),
            ADDRESS);
    property = id == null ? -1 : id;
  }

  private void subscription(String status, int endedDaysAgo) {
    jdbcTemplate.update("DELETE FROM subscription WHERE office_id = ?", office);
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, ended_at) VALUES (?, 'SOLO', ?,"
            + " CASE WHEN ? = 'ENDED' THEN now() - make_interval(days => ?) END)",
        office,
        status,
        status,
        endedDaysAgo);
  }

  private void revokeRegistration() {
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address,"
            + " applicant_registration_relation, revocation_reason, reviewed_at, revoked_at,"
            + " resulting_office_id) VALUES (?, 'REVOKED', 'INDIVIDUAL', '서울', ?, '1234567890',"
            + " '사무소', '홍대표', '010-0000-0000', '서울', '대표', '회수', now(), now(), ?)",
        owner.user().getId(),
        "LIC-" + office,
        office);
  }

  private ResultActions post(String url, String body) throws Exception {
    return mockMvc.perform(jsonPostAs(url, body, cookie));
  }

  private void assertQueriesAnswer() throws Exception {
    for (String url : EXISTING_GETS) {
      mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk());
    }
    for (var existing : EXISTING_POSTS.entrySet()) {
      post(existing.getKey(), existing.getValue()).andExpect(status().isOk());
    }
    post(FIELD_SEARCH, FIELD_SEARCH_BODY)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.incomplete").value(false))
        .andExpect(jsonPath("$.properties[0].propertyId").value(property));
    post(BUILDINGS, "{}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].address").value(ADDRESS));
    post(UNITS, UNITS_BODY)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.units[0].propertyId").value(property));
  }

  private void assertQueriesRefused(ErrorCode code) throws Exception {
    for (String url : EXISTING_GETS) {
      assertError(mockMvc.perform(authedGet(url, cookie)), code);
    }
    for (var existing : EXISTING_POSTS.entrySet()) {
      assertError(post(existing.getKey(), existing.getValue()), code);
    }
    assertError(post(FIELD_SEARCH, FIELD_SEARCH_BODY), code);
    assertError(post(BUILDINGS, "{}"), code);
    assertError(post(UNITS, UNITS_BODY), code);
  }

  private void assertWriteRestricted() throws Exception {
    assertError(post("/api/properties", "{}"), ErrorCode.OFFICE_WRITE_RESTRICTED);
  }

  @Test
  void 쓰기가_제한된_사무소도_현장_검색과_건물_조회를_기존_조회처럼_쓴다() throws Exception {
    for (String restricted : List.of("PRE_PAYMENT", "PAST_DUE_RESTRICTED", "SUSPENDED", "ENDED")) {
      subscription(restricted, 0);
      assertWriteRestricted();
      assertQueriesAnswer();
    }
  }

  @Test
  void 인증이_취소된_사무소도_현장_검색과_건물_조회를_기존_조회처럼_쓴다() throws Exception {
    revokeRegistration();
    assertWriteRestricted();
    assertQueriesAnswer();
  }

  @Test
  void 반환_기간이_끝나면_현장_검색과_건물_조회도_기존_조회처럼_막는다() throws Exception {
    subscription("ENDED", 31);
    assertQueriesRefused(ErrorCode.FORBIDDEN);
  }

  @Test
  void 약관_재동의가_남으면_현장_검색과_건물_조회도_기존_조회처럼_막는다() throws Exception {
    TermsFixtures.insert(
        jdbcTemplate,
        "TOS",
        "2026-12-01",
        "서비스 이용약관",
        "TERMS",
        true,
        "2026-06-01T00:00:00Z",
        true,
        "자동결제 안내 문구가 추가되었습니다");
    jdbcTemplate.update(
        "INSERT INTO terms_agreement (user_id, terms_code, terms_version, agreed, consent_path)"
            + " VALUES (?, 'TOS', '2026-09-01', true, 'SIGNUP_EMAIL')",
        owner.user().getId());
    assertQueriesRefused(ErrorCode.RECONSENT_REQUIRED);
  }

  private Map<String, String> officeRows() {
    Map<String, String> rows = new TreeMap<>();
    List<String> tables =
        jdbcTemplate.queryForList(
            "SELECT c.table_name FROM information_schema.columns c"
                + " JOIN information_schema.tables t USING (table_schema, table_name)"
                + " WHERE c.table_schema = 'public' AND c.column_name = 'office_id'"
                + " AND t.table_type = 'BASE TABLE'",
            String.class);
    for (String table : tables) {
      rows.put(
          table,
          jdbcTemplate.queryForObject(
              "SELECT count(*) || ':' || md5(coalesce(string_agg(t::text, '|' ORDER BY t::text),"
                  + " '')) FROM public."
                  + table
                  + " t WHERE t.office_id = ?",
              String.class,
              office));
    }
    return rows;
  }

  private long searchCounters() {
    Long count =
        jdbcTemplate.queryForObject(
            "SELECT coalesce(sum(request_count), 0) FROM rate_limit_counter"
                + " WHERE bucket_key LIKE 'FIELD\\_SEARCH\\_MEMBER:%'",
            Long.class);
    return count == null ? -1 : count;
  }

  @Test
  void 현장_검색과_건물_조회는_사무소_자료를_바꾸지_않고_검색_횟수만_센다() throws Exception {
    subscription("SUSPENDED", 0);
    Map<String, String> before = officeRows();
    long counted = searchCounters();
    assertThat(before).containsKeys("property", "customer", "task", "subscription");

    post(FIELD_SEARCH, FIELD_SEARCH_BODY).andExpect(status().isOk());
    post(BUILDINGS, "{}").andExpect(status().isOk());
    post(UNITS, UNITS_BODY).andExpect(status().isOk());

    assertThat(officeRows()).isEqualTo(before);
    assertThat(searchCounters()).isEqualTo(counted + 1);
  }
}
