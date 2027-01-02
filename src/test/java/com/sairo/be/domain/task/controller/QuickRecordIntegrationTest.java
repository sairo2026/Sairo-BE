package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@IntegrationTest
class QuickRecordIntegrationTest extends CustomerIntegrationTestBase {

  private static final String BASE = "/api/quick-records";
  private static final String DEFAULTS =
      "{\"dataSource\":\"전화 문의\",\"processingBasis\":\"CONTRACT_PERFORMANCE\","
          + "\"dataPurpose\":\"매물 상담\",\"retentionMonths\":12}";

  private JsonNode created(String path, String body, Cookie cookie, String key) throws Exception {
    var request =
        key == null
            ? onceAs(BASE + path, body, cookie)
            : jsonPostAs(BASE + path, body, cookie).header("Idempotency-Key", key);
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
        .perform(onceAs(BASE + "/customers", "{\"name\":\"김가상\"}", cookie))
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
        mockMvc.perform(onceAs(BASE + "/customers", "{\"memo\":\"문의\"}", cookie)),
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

  @ParameterizedTest
  @ValueSource(strings = {"customer", "property"})
  void 같은_키로_동시에_보내면_하나만_만든다(String kind) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    saveDefaults(cookie);
    boolean customer = "customer".equals(kind);
    String path = customer ? "/customers" : "/properties";
    String body =
        customer
            ? "{\"name\":\"동시 고객\"}"
            : "{\"name\":\"동시 매물\",\"categoryId\":" + categoryIdOf("APARTMENT") + "}";
    var start = new CountDownLatch(1);
    List<Long> ids = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<JsonNode>> calls = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        calls.add(
            pool.submit(
                () -> {
                  start.await();
                  return created(path, body, cookie, "same-" + kind);
                }));
      }
      start.countDown();
      for (Future<JsonNode> call : calls) {
        ids.add(call.get().get(kind + "Id").longValue());
      }
    }
    assertThat(ids.get(0)).isEqualTo(ids.get(1));
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM " + kind, Long.class))
        .isEqualTo(1);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM quick_record", Long.class))
        .isEqualTo(1);
    assertThat(storedResponse("same-" + kind)).isEqualTo(String.valueOf(ids.get(0)));
  }

  @Test
  void 멱등_키가_없거나_비어_있으면_저장하지_않고_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    saveDefaults(cookie);
    for (String path : List.of("/customers", "/properties")) {
      String body = "{\"name\":\"키 없는 저장\"}";
      assertFieldError(
          mockMvc.perform(jsonPostAs(BASE + path, body, cookie)), "Idempotency-Key", "REQUIRED");
      assertFieldError(
          mockMvc.perform(jsonPostAs(BASE + path, body, cookie).header("Idempotency-Key", " ")),
          "Idempotency-Key",
          "REQUIRED");
    }
    for (String table : List.of("customer", "property", "quick_record")) {
      assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class))
          .as(table)
          .isZero();
    }
  }

  private JsonNode pending(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc.perform(authedGet(BASE, cookie)).andExpect(status().isOk()).andReturn())
        .get("items");
  }

  @Test
  void 통화_중_번호만_남긴_고객을_나중에_찾아_채우고_정리를_끝낸다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(agent);
    saveDefaults(cookieOf(owner));
    long id =
        created("/customers", "{\"phone\":\"01012345678\"}", cookie, null)
            .get("customerId")
            .longValue();

    JsonNode found = pending(cookie).get(0);
    assertThat(found.get("targetId").longValue()).isEqualTo(id);
    assertThat(found.get("missing").valueStream().map(JsonNode::asString)).containsExactly("NAME");
    String url = "/api/customers/" + id;
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.phone").value("010-1234-5678"));
    mockMvc
        .perform(
            jsonPatchAs(url, "{\"name\":\"김가상\",\"memo\":\"전세 문의\"}", cookie, customerVersion(id)))
        .andExpect(status().isOk());

    JsonNode filled = pending(cookie).get(0);
    assertThat(filled.get("name").asString()).isEqualTo("김가상");
    assertThat(filled.get("missing")).isEmpty();
    mockMvc
        .perform(
            jsonPostAs(
                BASE + "/" + filled.get("quickRecordId").longValue() + "/complete", "", cookie))
        .andExpect(status().isNoContent());
    assertThat(pending(cookie)).isEmpty();
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("김가상"))
        .andExpect(jsonPath("$.memo").value("전세 문의"));
  }

  @Test
  void 합친_빠른_고객은_남은_고객으로_목록과_재전송에_이어진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    saveDefaults(cookie);
    long existing = createCustomer(cookie, "기존 고객", "010-7777-8888", owner.membership().getId());
    String body = "{\"phone\":\"01077778888\"}";
    long first = created("/customers", body, cookie, "merge-1").get("customerId").longValue();
    long record = pending(cookie).get(0).get("quickRecordId").longValue();

    mergeCustomers(cookie, existing, first);

    JsonNode items = pending(cookie);
    assertThat(items).hasSize(1);
    assertThat(items.get(0).get("quickRecordId").longValue()).isEqualTo(record);
    assertThat(items.get(0).get("targetId").longValue()).isEqualTo(existing);
    assertThat(items.get(0).get("name").asString()).isEqualTo("기존 고객");
    JsonNode replayed = created("/customers", body, cookie, "merge-1");
    assertThat(replayed.get("customerId").longValue()).isEqualTo(existing);
    assertThat(replayed.get("name").asString()).isEqualTo("기존 고객");
    assertThat(replayed.get("samePhoneCustomers")).isEmpty();

    long second = created("/customers", body, cookie, "merge-2").get("customerId").longValue();
    assertThat(pending(cookie)).hasSize(2);
    mergeCustomers(cookie, existing, second);
    JsonNode left = pending(cookie);
    assertThat(left).hasSize(1);
    assertThat(left.get(0).get("quickRecordId").longValue()).isEqualTo(record);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT completed_by_membership_id FROM quick_record WHERE customer_id = ?",
                Long.class,
                second))
        .isEqualTo(owner.membership().getId());
    assertThat(created("/customers", body, cookie, "merge-2").get("customerId").longValue())
        .isEqualTo(existing);
  }

  @Test
  void 중개보조원과_권한이_빠진_직원은_빠른_저장을_쓰지_못한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    saveDefaults(cookieOf(owner));
    Cookie worker = cookieOf(agent);
    created("/customers", "{\"name\":\"먼저 저장\"}", worker, "before");
    long record = pending(worker).get(0).get("quickRecordId").longValue();
    Cookie assistant = cookieOf(deputy);
    for (MockHttpServletRequestBuilder request :
        List.of(
            authedGet(BASE, assistant),
            authedGet(BASE + "/customer-defaults", assistant),
            jsonPutAs(BASE + "/customer-defaults", DEFAULTS, assistant, 1),
            onceAs(BASE + "/customers", "{\"name\":\"보조원 저장\"}", assistant),
            onceAs(BASE + "/properties", "{\"name\":\"보조원 매물\"}", assistant),
            jsonPostAs(BASE + "/" + record + "/complete", "", assistant))) {
      assertThat(mockMvc.perform(request).andReturn().getResponse().getStatus()).isEqualTo(403);
    }

    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED' WHERE id = ?",
        agent.membership().getId());
    for (MockHttpServletRequestBuilder request :
        List.of(
            jsonPostAs(BASE + "/customers", "{\"name\":\"먼저 저장\"}", worker)
                .header("Idempotency-Key", "before"),
            onceAs(BASE + "/customers", "{\"name\":\"나중 저장\"}", worker),
            onceAs(BASE + "/properties", "{\"name\":\"나중 매물\"}", worker),
            jsonPostAs(BASE + "/" + record + "/complete", "", worker))) {
      assertError(mockMvc.perform(request), ErrorCode.FORBIDDEN);
    }
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class))
        .isEqualTo(1);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM property", Long.class)).isZero();
    assertThat(pending(cookieOf(owner))).hasSize(1);
  }

  @Test
  void 다른_사무소에는_빠른_기록과_안내값과_같은_번호_고객이_보이지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    Cookie outsider = cookieOf(other);
    saveDefaults(cookie);
    String body = "{\"phone\":\"01077778888\"}";
    long id = created("/customers", body, cookie, "shared-key").get("customerId").longValue();

    assertThat(pending(outsider)).isEmpty();
    mockMvc
        .perform(authedGet(BASE + "/customer-defaults", outsider))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.configured").value(false));
    saveDefaults(outsider);
    JsonNode theirs = created("/customers", body, outsider, "shared-key");
    assertThat(theirs.get("customerId").longValue()).isNotEqualTo(id);
    assertThat(theirs.get("samePhoneCustomers")).isEmpty();
    long property = createProperty(cookie, "우리 매물", categoryIdOf("APARTMENT"));
    String insert =
        "INSERT INTO quick_record (office_id, %s, created_by_membership_id, created_at) VALUES"
            + " (?, ?, ?, now())";
    jdbcTemplate.update("DELETE FROM quick_record WHERE customer_id = ?", id);
    for (var target : Map.of("customer_id", id, "property_id", property).entrySet()) {
      assertThatThrownBy(
              () ->
                  jdbcTemplate.update(
                      insert.formatted(target.getKey()),
                      other.office().getId(),
                      target.getValue(),
                      other.membership().getId()))
          .as(target.getKey())
          .isInstanceOf(DataIntegrityViolationException.class);
    }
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
