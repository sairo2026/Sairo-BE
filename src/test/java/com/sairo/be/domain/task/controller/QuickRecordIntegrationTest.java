package com.sairo.be.domain.task.controller;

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
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@IntegrationTest
class QuickRecordIntegrationTest extends CustomerIntegrationTestBase {

  private static final String BASE = "/api/quick-records";
  private static final String DEFAULTS =
      "{\"dataSource\":\"전화 문의\",\"processingBasis\":\"CONTRACT_PERFORMANCE\","
          + "\"dataPurpose\":\"매물 상담\",\"retentionMonths\":12}";

  private JsonNode created(String path, String body, Cookie cookie, String key) throws Exception {
    var request = jsonPostAs(BASE + path, body, cookie);
    if (key != null) {
      request.header("Idempotency-Key", key);
    }
    return AuthFlowSupport.json(
        mockMvc.perform(request).andExpect(status().isCreated()).andReturn());
  }

  private void saveDefaults(Cookie owner) throws Exception {
    mockMvc
        .perform(jsonPutAs(BASE + "/customer-defaults", DEFAULTS, owner, null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.configured").value(true))
        .andExpect(jsonPath("$.version").value(1));
  }

  @Test
  void 사무소가_정한_안내값으로_번호만_저장하고_목록과_검색에서_바로_찾는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(agent);
    saveDefaults(cookieOf(owner));
    long existing = createCustomer(cookie, "기존 고객", "010-7777-8888", agent.membership().getId());

    JsonNode saved = created("/customers", "{\"phone\":\"01077778888\"}", cookie, null);

    long id = saved.get("customerId").longValue();
    assertThat(saved.get("name").asString()).isEqualTo("이름 미확인");
    assertThat(saved.get("phone").asString()).isEqualTo("010-7777-8888");
    assertThat(saved.get("dataSource").asString()).isEqualTo("전화 문의");
    assertThat(saved.get("samePhoneCustomers")).hasSize(1);
    assertThat(saved.get("samePhoneCustomers").get(0).get("customerId").longValue())
        .isEqualTo(existing);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT managing_membership_id FROM customer WHERE id = ?", Long.class, id))
        .isEqualTo(agent.membership().getId());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT retention_until = ((now() AT TIME ZONE 'Asia/Seoul')::date"
                    + " + interval '12 months')::date FROM customer WHERE id = ?",
                Boolean.class,
                id))
        .isTrue();
    mockMvc
        .perform(
            jsonPostAs("/api/customers/slice", "{\"criteria\":{\"keyword\":\"7777\"}}", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].customerId").value(id));
    mockMvc
        .perform(authedGet(BASE, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].targetType").value("CUSTOMER"))
        .andExpect(jsonPath("$.items[0].targetId").value(id))
        .andExpect(jsonPath("$.items[0].missing[0]").value("NAME"))
        .andExpect(jsonPath("$.hasNext").value(false));
  }

  @Test
  void 안내값이_없으면_빠진_항목을_모두_알리고_직접_보내면_저장한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(authedGet(BASE + "/customer-defaults", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.configured").value(false));
    mockMvc
        .perform(jsonPostAs(BASE + "/customers", "{\"name\":\"김가상\"}", cookie))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors.length()").value(4));
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class)).isZero();

    created(
        "/customers",
        "{\"name\":\"김가상\",\"dataSource\":\"방문\",\"processingBasis\":\"CONSENT\","
            + "\"dataPurpose\":\"상담\",\"retentionUntil\":\"2030-01-01\"}",
        cookie,
        null);
    assertFieldError(
        mockMvc.perform(jsonPostAs(BASE + "/customers", "{\"memo\":\"문의\"}", cookie)),
        "name",
        "REQUIRED");
  }

  @Test
  void 같은_멱등_키의_재전송은_한_번만_저장한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    saveDefaults(cookie);
    JsonNode first = created("/customers", "{\"name\":\"재전송\"}", cookie, "quick-1");
    JsonNode second = created("/customers", "{\"name\":\"재전송\"}", cookie, "quick-1");
    assertThat(OffsetDateTime.parse(second.get("createdAt").asString()).toInstant())
        .isEqualTo(OffsetDateTime.parse(first.get("createdAt").asString()).toInstant());
    ((ObjectNode) first).remove("createdAt");
    ((ObjectNode) second).remove("createdAt");
    assertThat(second).isEqualTo(first);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class))
        .isEqualTo(1);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM quick_record", Long.class))
        .isEqualTo(1);
  }

  @Test
  void 안내값은_대표만_바꾸고_먼저_바뀐_값을_덮어쓰지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    String url = BASE + "/customer-defaults";
    assertThat(
            mockMvc
                .perform(jsonPutAs(url, DEFAULTS, cookieOf(agent), null))
                .andReturn()
                .getResponse()
                .getStatus())
        .isEqualTo(403);
    saveDefaults(cookie);
    assertError(
        mockMvc.perform(jsonPutAs(url, DEFAULTS, cookie, null)), ErrorCode.VERSION_CONFLICT);
    mockMvc
        .perform(jsonPutAs(url, DEFAULTS.replace("12", "24"), cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.retentionMonths").value(24))
        .andExpect(jsonPath("$.version").value(2));
    assertError(mockMvc.perform(jsonPutAs(url, DEFAULTS, cookie, 1)), ErrorCode.VERSION_CONFLICT);
    assertFieldError(
        mockMvc.perform(
            jsonPutAs(url, DEFAULTS.replace("CONTRACT_PERFORMANCE", "UNSPECIFIED"), cookie, 2)),
        "processingBasis",
        "NOT_ALLOWED");
  }

  private long unclassifiedCategories() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM property_category WHERE code = 'UNCLASSIFIED'", Long.class);
  }

  private String visibleCategories(Cookie cookie) throws Exception {
    return mockMvc
        .perform(authedGet("/api/property-categories", cookie))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
  }

  @Test
  void 매물명만으로_미분류_임시저장하고_분류하기_전에는_활성으로_바꾸지_못한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    String categories = visibleCategories(cookie);
    assertThat(unclassifiedCategories()).isZero();
    JsonNode saved = created("/properties", "{\"name\":\"역삼 투룸\"}", cookie, null);
    created(
        "/properties",
        "{\"name\":\"역삼 원룸\"}",
        cookieOf(newStaff(OfficeMembershipRole.OWNER)),
        null);
    assertThat(unclassifiedCategories()).isEqualTo(1);
    assertThat(visibleCategories(cookie)).isEqualTo(categories);
    long id = saved.get("propertyId").longValue();
    assertThat(saved.get("unclassified").booleanValue()).isTrue();
    assertThat(saved.get("registrationStage").asString()).isEqualTo("DRAFT");
    mockMvc
        .perform(authedGet(BASE, cookie))
        .andExpect(jsonPath("$.items[0].targetType").value("PROPERTY"))
        .andExpect(jsonPath("$.items[0].missing[0]").value("CATEGORY"));
    String url = "/api/properties/" + id;
    assertFieldError(
        mockMvc.perform(
            jsonPatchAs(
                url, "{\"address\":\"서울 강남구\",\"registrationStage\":\"ACTIVE\"}", cookie, 1)),
        "categoryId",
        "REQUIRED");
    mockMvc
        .perform(authedGet("/api/property-categories", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[?(@.name == '미분류')]").isEmpty());
    mockMvc
        .perform(
            jsonPatchAs(
                url + "/category", "{\"categoryId\":" + categoryIdOf("APARTMENT") + "}", cookie, 1))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            jsonPatchAs(
                url,
                "{\"address\":\"서울 강남구\",\"registrationStage\":\"ACTIVE\"}",
                cookie,
                (int) propertyVersion(id)))
        .andExpect(status().isOk());
    mockMvc.perform(authedGet(BASE, cookie)).andExpect(jsonPath("$.items").isEmpty());
  }

  @Test
  void 정리할_기록은_사무소와_권한을_지키고_완료하면_사라진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    created("/properties", "{\"name\":\"대표 매물\"}", cookie, null);
    created("/properties", "{\"name\":\"직원 매물\"}", cookieOf(agent), null);
    JsonNode page =
        AuthFlowSupport.json(mockMvc.perform(authedGet(BASE, cookie)).andReturn()).get("items");
    assertThat(page).hasSize(2);
    long record = page.get(0).get("quickRecordId").longValue();
    mockMvc
        .perform(authedGet(BASE + "?mine=true", cookieOf(agent)))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].name").value("직원 매물"));
    mockMvc
        .perform(authedGet(BASE + "?cursor=" + record, cookie))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].name").value("대표 매물"));
    assertFieldError(
        mockMvc.perform(authedGet(BASE + "?cursor=abc", cookie)), "cursor", "INVALID_FORMAT");
    mockMvc
        .perform(authedGet(BASE, cookieOf(other)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isEmpty());
    mockMvc.perform(authedGet(BASE, cookieOf(deputy))).andExpect(status().isForbidden());
    assertError(
        mockMvc.perform(jsonPostAs(BASE + "/" + record + "/complete", "", cookieOf(other))),
        ErrorCode.RESOURCE_NOT_FOUND);
    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(jsonPostAs(BASE + "/" + record + "/complete", "", cookie))
          .andExpect(status().isNoContent());
    }
    mockMvc
        .perform(authedGet(BASE, cookie))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].name").value("대표 매물"));
  }

  private String storedResponse(String key) {
    return jdbcTemplate.queryForObject(
        "SELECT response_body::text FROM idempotency_record WHERE idempotency_key = ?",
        String.class,
        key);
  }

  @Test
  void 멱등_기록에는_번호만_남고_지운_고객은_재전송으로_다시_보이지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    saveDefaults(cookie);
    createCustomer(cookie, "같은 번호 고객", "010-7777-8888", owner.membership().getId());
    String body = "{\"name\":\"지울 고객\",\"phone\":\"01077778888\"}";
    long id = created("/customers", body, cookie, "quick-gone").get("customerId").longValue();

    assertThat(storedResponse("quick-gone")).isEqualTo(String.valueOf(id));
    mockMvc
        .perform(
            deleteAs("/api/customers/" + id, cookie)
                .header("If-Match", String.valueOf(customerVersion(id))))
        .andExpect(status().isNoContent());
    assertError(
        mockMvc.perform(
            jsonPostAs(BASE + "/customers", body, cookie).header("Idempotency-Key", "quick-gone")),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class))
        .isEqualTo(1);
  }

  @Test
  void 매물을_같은_키로_동시에_보내면_하나만_만든다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    String body = "{\"name\":\"동시 매물\",\"categoryId\":" + categoryIdOf("APARTMENT") + "}";
    var start = new CountDownLatch(1);
    List<Long> ids = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<JsonNode>> calls = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        calls.add(
            pool.submit(
                () -> {
                  start.await();
                  return created("/properties", body, cookie, "same-property");
                }));
      }
      start.countDown();
      for (Future<JsonNode> call : calls) {
        ids.add(call.get().get("propertyId").longValue());
      }
    }
    assertThat(ids.get(0)).isEqualTo(ids.get(1));
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM property", Long.class))
        .isEqualTo(1);
    assertThat(storedResponse("same-property")).isEqualTo(String.valueOf(ids.get(0)));
  }

  @Test
  void 같은_번호_고객이_더_있으면_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    saveDefaults(cookie);
    long member = owner.membership().getId();
    for (int i = 0; i < 5; i++) {
      createCustomer(cookie, "고객 " + i, "010-7777-8888", member);
    }
    String body = "{\"phone\":\"01077778888\"}";
    JsonNode five = created("/customers", body, cookie, null);
    assertThat(five.get("samePhoneCustomers")).hasSize(5);
    assertThat(five.get("samePhoneHasMore").booleanValue()).isFalse();
    JsonNode six = created("/customers", body, cookie, null);
    assertThat(six.get("samePhoneCustomers")).hasSize(5);
    assertThat(six.get("samePhoneHasMore").booleanValue()).isTrue();
  }
}
