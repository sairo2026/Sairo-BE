package com.sairo.be.domain.customer.controller;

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
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CustomerInquiryIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private Cookie cookie;
  private long customer;

  @BeforeEach
  void customer() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "고객");
  }

  private static String url(long customerId) {
    return "/api/customers/" + customerId + "/inquiries";
  }

  private long condition(long customerId) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'JEONSE')"
            + " RETURNING id",
        Long.class,
        customerId);
  }

  private long create(long customerId, String body) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(onceAs(url(customerId), body, cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("inquiryId")
        .longValue();
  }

  @Test
  void 한_사람의_문의마다_상태를_따로_두고_바뀐_기록을_남긴다() throws Exception {
    long condition = condition(customer);
    long property = createProperty(cookie, "내놓은 집", categoryIdOf("APARTMENT"));
    long demand =
        create(
            customer,
            "{\"role\":\"DEMAND\",\"title\":\"역삼 전세\",\"demandConditionId\":" + condition + "}");
    long selling = create(customer, "{\"role\":\"OWNER\",\"propertyId\":" + property + "}");
    mockMvc
        .perform(
            jsonPatchAs(
                url(customer) + "/" + demand,
                "{\"status\":\"RECOMMENDED\",\"statusNote\":\"두 곳 안내\"}",
                cookie,
                1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RECOMMENDED"))
        .andExpect(jsonPath("$.title").value("역삼 전세"))
        .andExpect(jsonPath("$.version").value(2));
    assertError(
            mockMvc.perform(
                jsonPatchAs(url(customer) + "/" + demand, "{\"status\":\"FAILED\"}", cookie, 1)),
            ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.currentVersion").value(2));
    mockMvc
        .perform(authedGet(url(customer), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].inquiryId").value(demand))
        .andExpect(jsonPath("$.items[0].dealType").value("JEONSE"))
        .andExpect(jsonPath("$.items[1].inquiryId").value(selling))
        .andExpect(jsonPath("$.items[1].status").value("INQUIRY"))
        .andExpect(jsonPath("$.items[1].propertyName").value("내놓은 집"));
    mockMvc
        .perform(authedGet(url(customer) + "/" + demand + "/history", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].fromStatus").value("INQUIRY"))
        .andExpect(jsonPath("$.items[0].toStatus").value("RECOMMENDED"));
  }

  @Test
  void 지운_희망_조건은_문의에_보이지_않고_고를_수_없으며_끝난_조건은_그대로_남는다() throws Exception {
    long deleted = condition(customer);
    long ended = condition(customer);
    long first = create(customer, "{\"role\":\"DEMAND\",\"demandConditionId\":" + deleted + "}");
    long second = create(customer, "{\"role\":\"DEMAND\",\"demandConditionId\":" + ended + "}");
    jdbcTemplate.update(
        "UPDATE customer_demand_condition SET deleted_at = now() WHERE id = ?", deleted);
    jdbcTemplate.update(
        "UPDATE customer_demand_condition SET ended_at = now(), end_reason = 'CONTRACTED'"
            + " WHERE id = ?",
        ended);

    mockMvc
        .perform(authedGet(url(customer), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].inquiryId").value(second))
        .andExpect(jsonPath("$.items[0].demandConditionId").value(ended))
        .andExpect(jsonPath("$.items[1].inquiryId").value(first))
        .andExpect(jsonPath("$.items[1].demandConditionId").isEmpty())
        .andExpect(jsonPath("$.items[1].dealType").isEmpty());
    mockMvc
        .perform(jsonPatchAs(url(customer) + "/" + first, "{\"status\":\"CONTACTED\"}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CONTACTED"));
    assertError(
        mockMvc.perform(
            onceAs(
                url(customer),
                "{\"role\":\"DEMAND\",\"demandConditionId\":" + deleted + "}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 병합된_고객의_문의는_최종_고객에서_이어진다() throws Exception {
    long merged = insertCustomer(owner.office().getId(), owner.membership().getId(), "합친 고객");
    long inquiry = create(merged, "{\"role\":\"OCCUPANT\"}");
    mergeRow(customer, merged, owner.membership().getId());
    mockMvc
        .perform(authedGet(url(merged), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.customerId").value(customer))
        .andExpect(jsonPath("$.items[0].inquiryId").value(inquiry));
    mockMvc
        .perform(jsonPatchAs(url(customer) + "/" + inquiry, "{\"status\":\"ON_HOLD\"}", cookie, 1))
        .andExpect(status().isOk());
  }

  @Test
  void 다른_고객의_조건과_다른_사무소와_중개보조원을_막는다() throws Exception {
    long stranger = insertCustomer(owner.office().getId(), owner.membership().getId(), "다른 고객");
    long foreign = condition(stranger);
    assertError(
        mockMvc.perform(
            onceAs(
                url(customer),
                "{\"role\":\"DEMAND\",\"demandConditionId\":" + foreign + "}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        mockMvc.perform(
            onceAs(
                url(customer),
                "{\"role\":\"OWNER\",\"demandConditionId\":" + condition(customer) + "}",
                cookie)),
        "demandConditionId",
        "NOT_ALLOWED");
    long inquiry = create(customer, "{\"role\":\"DEMAND\"}");
    assertError(
        mockMvc.perform(
            jsonPatchAs(url(stranger) + "/" + inquiry, "{\"status\":\"FAILED\"}", cookie, 1)),
        ErrorCode.RESOURCE_NOT_FOUND);
    var other = newStaff(OfficeMembershipRole.OWNER);
    assertError(
        mockMvc.perform(authedGet(url(customer), cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    mockMvc.perform(authedGet(url(customer), cookieOf(deputy))).andExpect(status().isForbidden());
  }

  private void saveHours(long id, String day, String note) throws Exception {
    mockMvc
        .perform(
            jsonPutAs(
                "/api/customers/" + id + "/contact-hours",
                "{\"windows\":[{\"day\":\""
                    + day
                    + "\",\"from\":\"10:00\",\"to\":\"12:00\"}],\"note\":\""
                    + note
                    + "\"}",
                cookie,
                null))
        .andExpect(status().isOk());
  }

  @Test
  void 합친_고객의_연락_가능_시간이_스무_건을_넘으면_더_있다고_알린다() throws Exception {
    long office = owner.office().getId();
    long member = owner.membership().getId();
    String hours = "/api/customers/" + customer + "/contact-hours";
    for (int i = 0; i < 21; i++) {
      long merged = insertCustomer(office, member, "합친 고객 " + i);
      mergeRow(customer, merged, member);
      jdbcTemplate.update(
          "INSERT INTO customer_contact_hours (customer_id, office_id, windows, updated_at) VALUES"
              + " (?, ?, '[]', now())",
          merged,
          office);
    }
    mockMvc
        .perform(authedGet(hours, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.mergedHours.length()").value(20))
        .andExpect(jsonPath("$.mergedHoursHasMore").value(false));

    saveHours(customer, "FRI", "남는 고객");
    mockMvc
        .perform(authedGet(hours, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.mergedHours.length()").value(20))
        .andExpect(jsonPath("$.mergedHoursHasMore").value(true));
  }

  @Test
  void 합친_뒤에도_연락_가능_시간이_사라지지_않고_남은_고객의_값을_먼저_보인다() throws Exception {
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long first = insertCustomer(office, member, "먼저 합친 고객");
    long second = insertCustomer(office, member, "나중에 합친 고객");
    String hours = "/api/customers/" + customer + "/contact-hours";
    saveHours(first, "MON", "첫 고객");
    mergeCustomers(cookie, customer, first);
    mockMvc
        .perform(authedGet(hours, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.windows[0].day").value("MON"))
        .andExpect(jsonPath("$.note").value("첫 고객"))
        .andExpect(jsonPath("$.sourceCustomerId").value(first))
        .andExpect(jsonPath("$.version").value(0))
        .andExpect(jsonPath("$.mergedHours.length()").value(0));

    saveHours(second, "TUE", "둘째 고객");
    saveHours(customer, "FRI", "남는 고객");
    mergeCustomers(cookie, customer, second);
    mockMvc
        .perform(authedGet(hours, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.windows[0].day").value("FRI"))
        .andExpect(jsonPath("$.note").value("남는 고객"))
        .andExpect(jsonPath("$.sourceCustomerId").doesNotExist())
        .andExpect(jsonPath("$.version").value(1))
        .andExpect(jsonPath("$.mergedHours.length()").value(2))
        .andExpect(jsonPath("$.mergedHours[0].customerId").value(second))
        .andExpect(jsonPath("$.mergedHours[0].windows[0].day").value("TUE"))
        .andExpect(jsonPath("$.mergedHours[1].note").value("첫 고객"));
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM customer_contact_hours", Long.class))
        .isEqualTo(3);
  }

  @Test
  void 연락_가능_시간은_버전을_맞춰_저장한다() throws Exception {
    String hours = "/api/customers/" + customer + "/contact-hours";
    mockMvc
        .perform(authedGet(hours, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.windows.length()").value(0))
        .andExpect(jsonPath("$.version").value(0));
    String body =
        "{\"windows\":[{\"day\":\"MON\",\"from\":\"10:00\",\"to\":\"24:00\"}],"
            + "\"note\":\"문자 먼저\"}";
    mockMvc
        .perform(jsonPutAs(hours, body, cookie, null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.windows[0].to").value("24:00"))
        .andExpect(jsonPath("$.note").value("문자 먼저"))
        .andExpect(jsonPath("$.version").value(1));
    assertError(mockMvc.perform(jsonPutAs(hours, body, cookie, null)), ErrorCode.VERSION_CONFLICT);
    mockMvc
        .perform(jsonPutAs(hours, "{\"windows\":[]}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(2));
    assertFieldError(
        mockMvc.perform(
            jsonPutAs(
                hours,
                "{\"windows\":[{\"day\":\"MON\",\"from\":\"18:00\",\"to\":\"10:00\"}]}",
                cookie,
                2)),
        "windows",
        "OUT_OF_RANGE");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT version FROM customer_contact_hours WHERE customer_id = ?",
                Long.class,
                customer))
        .isEqualTo(2);
  }

  @Test
  void 문의가_있는_고객과_매물은_DB에서도_함께_지워지지_않는다() throws Exception {
    long property = createProperty(cookie, "내놓은 집", categoryIdOf("APARTMENT"));
    long inquiry = create(customer, "{\"role\":\"OWNER\",\"propertyId\":" + property + "}");
    assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM customer WHERE id = ?", customer))
        .isInstanceOf(DataIntegrityViolationException.class);
    jdbcTemplate.update("DELETE FROM entity_lifecycle_event WHERE property_id = ?", property);
    assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM property WHERE id = ?", property))
        .isInstanceOf(DataIntegrityViolationException.class);
    mockMvc
        .perform(deleteAs("/api/properties/" + property, cookie).header("If-Match", "1"))
        .andExpect(status().isNoContent());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT property_id FROM customer_inquiry WHERE id = ?", Long.class, inquiry))
        .isEqualTo(property);
  }

  @Test
  void 문의_등록의_재전송은_지금_문의를_돌려주고_멱등_기록에는_번호만_남긴다() throws Exception {
    String body = "{\"role\":\"DEMAND\",\"title\":\"역삼 전세\",\"statusNote\":\"메모\"}";
    long id = 0;
    for (int i = 0; i < 2; i++) {
      JsonNode saved =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      jsonPostAs(url(customer), body, cookie)
                          .header("Idempotency-Key", "inquiry-1"))
                  .andExpect(status().isCreated())
                  .andExpect(jsonPath("$.title").value("역삼 전세"))
                  .andReturn());
      id = saved.get("inquiryId").longValue();
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT response_body::text FROM idempotency_record WHERE idempotency_key ="
                    + " 'inquiry-1'",
                String.class))
        .isEqualTo(String.valueOf(id));
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer_inquiry", Long.class))
        .isEqualTo(1);
  }

  @Test
  void 멱등_키_없이는_문의를_저장하지_않는다() throws Exception {
    String body = "{\"role\":\"DEMAND\"}";
    assertFieldError(
        mockMvc.perform(jsonPostAs(url(customer), body, cookie)), "Idempotency-Key", "REQUIRED");
    assertFieldError(
        mockMvc.perform(jsonPostAs(url(customer), body, cookie).header("Idempotency-Key", " ")),
        "Idempotency-Key",
        "REQUIRED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer_inquiry", Long.class))
        .isZero();
  }

  @Test
  void 다른_사무소의_고객과_매물은_DB에서도_문의와_연락_시간에_이어지지_않는다() throws Exception {
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long stranger = insertCustomer(other.office().getId(), other.membership().getId(), "다른 사무소 고객");
    long property = createProperty(cookieOf(other), "다른 사무소 매물", categoryIdOf("APARTMENT"));
    String inquiry =
        "INSERT INTO customer_inquiry (office_id, customer_id, role, property_id, status,"
            + " status_changed_at, created_by_membership_id, created_at, updated_at) VALUES (?, ?,"
            + " 'OWNER', ?, 'INQUIRY', now(), ?, now(), now())";
    assertThatThrownBy(() -> jdbcTemplate.update(inquiry, office, stranger, null, member))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbcTemplate.update(inquiry, office, customer, property, member))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "INSERT INTO customer_contact_hours (customer_id, office_id, windows,"
                        + " updated_at) VALUES (?, ?, '[]', now())",
                    stranger,
                    office))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertError(
        mockMvc.perform(
            onceAs(url(customer), "{\"role\":\"OWNER\",\"propertyId\":" + property + "}", cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 문의_이력이_쉰_건을_넘으면_더_있다고_알린다() throws Exception {
    long inquiry = create(customer, "{\"role\":\"DEMAND\"}");
    String insert =
        "INSERT INTO customer_inquiry_event (inquiry_id, from_status, to_status,"
            + " actor_membership_id, created_at) SELECT ?, 'INQUIRY', 'CONTACTED', ?, now() FROM"
            + " generate_series(1, ?)";
    long member = owner.membership().getId();
    String history = url(customer) + "/" + inquiry + "/history";
    jdbcTemplate.update(insert, inquiry, member, 50);
    mockMvc
        .perform(authedGet(history, cookie))
        .andExpect(jsonPath("$.items.length()").value(50))
        .andExpect(jsonPath("$.hasMore").value(false));
    jdbcTemplate.update(insert, inquiry, member, 1);
    mockMvc
        .perform(authedGet(history, cookie))
        .andExpect(jsonPath("$.items.length()").value(50))
        .andExpect(jsonPath("$.hasMore").value(true));
  }

  @Test
  void 문의마다_방문_방법을_고르고_지우며_고객과_매물_상세에는_나가지_않는다() throws Exception {
    long property = createProperty(cookie, "내놓은 집", categoryIdOf("APARTMENT"));
    long inquiry =
        create(
            customer,
            "{\"role\":\"OCCUPANT\",\"propertyId\":"
                + property
                + ",\"visitMethod\":\"OCCUPANT_PRESENT\"}");
    long unset = create(customer, "{\"role\":\"DEMAND\"}");
    String path = url(customer) + "/" + inquiry;
    mockMvc
        .perform(authedGet(url(customer), cookie))
        .andExpect(
            jsonPath("$.items[?(@.inquiryId == " + inquiry + ")].visitMethod")
                .value("OCCUPANT_PRESENT"))
        .andExpect(
            jsonPath("$.items[?(@.inquiryId == " + unset + ")].visitMethod").value((Object) null));
    mockMvc
        .perform(jsonPatchAs(path, "{\"status\":\"CONTACTED\"}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visitMethod").value("OCCUPANT_PRESENT"));
    for (String detail : List.of("/api/properties/" + property, "/api/customers/" + customer)) {
      assertThat(
              mockMvc
                  .perform(authedGet(detail, cookie))
                  .andExpect(status().isOk())
                  .andReturn()
                  .getResponse()
                  .getContentAsString())
          .doesNotContain("visitMethod", "OCCUPANT_PRESENT");
    }
    assertFieldError(
        mockMvc.perform(jsonPatchAs(path, "{\"visitMethod\":\"PASSWORD\"}", cookie, 2)),
        "visitMethod",
        "NOT_ALLOWED");
    mockMvc
        .perform(jsonPatchAs(path, "{\"visitMethod\":null}", cookie, 2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visitMethod").value((Object) null));
  }

  @Test
  void 병합으로_문의가_100건을_넘으면_다음_쪽까지_빠짐없이_읽는다() throws Exception {
    long merged = insertCustomer(owner.office().getId(), owner.membership().getId(), "합친 고객");
    for (long id : List.of(customer, merged)) {
      jdbcTemplate.update(
          "INSERT INTO customer_inquiry (office_id, customer_id, role, status, status_changed_at,"
              + " created_by_membership_id, created_at, updated_at) SELECT ?, ?, 'DEMAND',"
              + " 'INQUIRY', now(), ?, now(), TIMESTAMPTZ '2026-02-01T00:00:00Z' + (g / 7) *"
              + " interval '1 microsecond' FROM generate_series(1, 100) g",
          owner.office().getId(),
          id,
          owner.membership().getId());
    }
    mockMvc
        .perform(authedGet(url(customer), cookie))
        .andExpect(jsonPath("$.items.length()").value(100))
        .andExpect(jsonPath("$.hasMore").value(false))
        .andExpect(jsonPath("$.nextCursor").value((Object) null));
    mergeInto(customer, merged);

    List<Long> seen = new ArrayList<>();
    String cursor = "";
    for (int page = 0; page < 2; page++) {
      JsonNode found =
          AuthFlowSupport.json(
              mockMvc
                  .perform(authedGet(url(customer) + cursor, cookie))
                  .andExpect(status().isOk())
                  .andReturn());
      found.get("items").forEach(item -> seen.add(item.get("inquiryId").longValue()));
      assertThat(found.get("hasMore").booleanValue()).isEqualTo(page == 0);
      cursor = "?cursor=" + found.get("nextCursor").asString("");
    }
    assertThat(seen).hasSize(200).doesNotHaveDuplicates();
    assertFieldError(
        mockMvc.perform(authedGet(url(customer) + "?cursor=abc", cookie)),
        "cursor",
        "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(onceAs(url(customer), "{\"role\":\"DEMAND\"}", cookie)),
        "inquiries",
        "OUT_OF_RANGE");
  }

  private void mergeInto(long primary, long merged) {
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) VALUES (?, ?, ?)",
        primary,
        merged,
        owner.membership().getId());
  }
}
