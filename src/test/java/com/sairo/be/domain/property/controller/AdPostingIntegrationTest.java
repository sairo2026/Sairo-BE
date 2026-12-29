package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.OfficeDataPurger;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.AdSyncService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

class AdPostingIntegrationTest extends AdIntegrationTestBase {

  private static final ZoneId KST = ZoneId.of("Asia/Seoul");

  @Autowired private OfficeDataPurger purger;
  @Autowired private AdSyncService sync;

  private void changeOwner(String column, Object value) {
    jdbcTemplate.update("UPDATE property SET " + column + " = ? WHERE id = ?", value, property);
  }

  private long count(String table) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE office_id = " + officeId, Long.class);
  }

  @Test
  void 확인과_내보내기와_게시_기록과_내림까지_차례로_남긴다() throws Exception {
    saveProfile(property);
    long posting = confirmed(property, channel);
    assertThat(statusOf(posting)).isEqualTo("READY NONE ");
    assertError(
        mockMvc.perform(request(posting, "posted", "{}", agentCookie)),
        ErrorCode.INVALID_TRANSITION);

    JsonNode export = act(posting, "export", "", agentCookie);
    assertThat(export.get("fileName").asString()).isEqualTo("ad-" + posting + ".csv");
    assertThat(export.get("text").asString())
        .contains("소재지: 서울특별시 시험구 시험동 100-1", "사무소 전화: " + PHONE);

    JsonNode posted =
        act(posting, "posted", "{\"externalUrl\":\"https://example.com/1\"}", agentCookie);
    assertThat(posted.get("state").asString()).isEqualTo("POSTED");
    assertThat(posted.get("externalUrl").asString()).isEqualTo("https://example.com/1");
    assertError(
        mockMvc.perform(request(posting, "cancel", "", agentCookie)), ErrorCode.INVALID_TRANSITION);
    assertThat(
            act(posting, "withdrawn", "{\"reason\":\"CLIENT_REQUEST\"}", ownerCookie)
                .get("state")
                .asString())
        .isEqualTo("WITHDRAWN");
    assertError(
        mockMvc.perform(request(posting, "export", "", agentCookie)), ErrorCode.INVALID_TRANSITION);
    assertThat(tasks()).isEmpty();
    assertThat(
            ok(authedGet("/api/ad-postings/" + posting, agentCookie))
                .get("events")
                .valueStream()
                .map(event -> event.get("action").asString()))
        .containsExactly("WITHDRAWN", "POSTED", "EXPORTED", "CONFIRMED");
    confirmed(property, channel);
  }

  @ParameterizedTest
  @ValueSource(strings = {"FIELDS", "LONG_TEXT", "SHORT_TEXT"})
  void 어떤_양식에도_동호와_소유자와_메모와_상세주소가_없다(String format) throws Exception {
    long other = newChannel("채널 " + format, format);
    jdbcTemplate.update(
        "UPDATE property SET description = '내부 설명 문장', duplicate_override_reason = '내부 사유'"
            + " WHERE id = ?",
        property);
    saveProfile(property);
    long posting = confirmed(property, other);
    String response = act(posting, "export", "", agentCookie).toString();
    assertThat(response)
        .doesNotContain("101동", "1203호", OWNER_NAME, OWNER_PHONE, MEMO, "내부 설명", "내부 사유");
    JsonNode export =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/ad-postings/" + posting, agentCookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(export.toString()).doesNotContain("101동", OWNER_NAME, OWNER_PHONE, MEMO);
  }

  @ParameterizedTest
  @ValueSource(strings = {"101동 남향", "1203호 급매", "가나다라 소유", "문의 010-1234-5678", "최저 구천만원까지 조정 가능"})
  void 광고_정보에_적은_비공개_내용은_저장하지_않는다(String text) throws Exception {
    assertFieldError(
        mockMvc.perform(
            jsonPutAs(
                "/api/properties/" + property + "/ad-profile",
                profile("역세권", text),
                agentCookie,
                null)),
        "body",
        "NOT_ALLOWED");
    assertThat(count("property_ad_profile")).isZero();
  }

  @Test
  void 나중에_소유자로_연결된_이름이_문구에_있으면_내보내기를_막는다() throws Exception {
    ok(
        jsonPutAs(
            "/api/properties/" + property + "/ad-profile",
            profile("하늘바다 전망", "좋습니다."),
            agentCookie,
            null));
    long posting = confirmed(property, channel);
    long person = insertCustomer(officeId, agent.membership().getId(), "하늘바다");
    linkOwnerOccupant(officeId, property, person, "OWNER", "2021-01-01");
    assertError(
            mockMvc.perform(request(posting, "export", "", agentCookie)),
            ErrorCode.AD_EXPORT_BLOCKED)
        .andExpect(jsonPath("$.blockers[0]").value("PRIVATE_DATA"));
  }

  @Test
  void 법정_항목이_빠지거나_안내를_확인하지_않거나_내용이_바뀌면_확인할_수_없다() throws Exception {
    JsonNode empty = preview(property, channel);
    assertThat(empty.get("exportable").booleanValue()).isFalse();
    assertThat(empty.get("blockers").toString()).contains("PROFILE");
    saveProfile(property);
    String body = confirmBody(property, channel);
    assertError(
            mockMvc.perform(
                jsonPostAs(
                    "/api/ad-postings", body.replace("[\"BUILDING_DONG\"]", "[]"), agentCookie)),
            ErrorCode.AD_EXPORT_BLOCKED)
        .andExpect(jsonPath("$.blockers[0]").value("ACKNOWLEDGE_REQUIRED"))
        .andExpect(jsonPath("$.notices[0]").value("BUILDING_DONG"));
    changeRent(700_000);
    assertError(
            mockMvc.perform(jsonPostAs("/api/ad-postings", body, agentCookie)),
            ErrorCode.AD_EXPORT_BLOCKED)
        .andExpect(jsonPath("$.blockers[0]").value("CONTENT_CHANGED"));
    jdbcTemplate.update("DELETE FROM ad_contact WHERE office_id = ?", officeId);
    assertError(
            mockMvc.perform(
                jsonPostAs("/api/ad-postings", confirmBody(property, channel), agentCookie)),
            ErrorCode.AD_EXPORT_BLOCKED)
        .andExpect(jsonPath("$.blockers[0]").value("OFFICE_PHONE"));
    assertThat(count("ad_posting")).isZero();
  }

  @Test
  void 담당자만_확인하고_담당자가_바뀌면_다시_확인해야_내보낸다() throws Exception {
    saveProfile(property);
    assertError(
        mockMvc.perform(
            jsonPostAs("/api/ad-postings", confirmBody(property, channel), ownerCookie)),
        ErrorCode.FORBIDDEN);
    long posting = confirmed(property, channel);
    ok(
        jsonPatchAs(
            "/api/properties/" + property,
            "{\"managingMembershipId\":" + owner.membership().getId() + "}",
            ownerCookie,
            propertyVersion(property)));
    assertError(mockMvc.perform(request(posting, "export", "", agentCookie)), ErrorCode.FORBIDDEN);
    assertError(
            mockMvc.perform(request(posting, "export", "", ownerCookie)),
            ErrorCode.AD_EXPORT_BLOCKED)
        .andExpect(jsonPath("$.blockers[0]").value("MANAGER_CHANGED"));
    act(posting, "reconfirm", reconfirmBody(posting), ownerCookie);
    act(posting, "export", "", ownerCookie);
  }

  @Test
  void 같은_채널에_같은_매물을_두_번_올리지_못하고_같은_주소는_확인을_받는다() throws Exception {
    saveProfile(property);
    String body = confirmBody(property, channel);
    long posting = confirmed(property, channel);
    assertError(
            mockMvc.perform(jsonPostAs("/api/ad-postings", body, agentCookie)),
            ErrorCode.AD_POSTING_DUPLICATED)
        .andExpect(jsonPath("$.postingId").value(posting));
    confirmed(property, newChannel("채널 나", "SHORT_TEXT"));

    long twin = listedProperty("같은 집", "서울특별시 시험구 시험동 100-1");
    saveProfile(twin);
    assertThat(preview(twin, channel).get("notices").toString()).contains("DUPLICATE_ADDRESS");
    assertError(
            mockMvc.perform(
                jsonPostAs("/api/ad-postings", confirmBody(twin, channel), agentCookie)),
            ErrorCode.AD_EXPORT_BLOCKED)
        .andExpect(jsonPath("$.blockers[0]").value("ACKNOWLEDGE_REQUIRED"));
    mockMvc
        .perform(
            jsonPostAs(
                "/api/ad-postings",
                confirmBody(twin, channel)
                    .replace("\"BUILDING_DONG\"", "\"BUILDING_DONG\",\"DUPLICATE_ADDRESS\""),
                agentCookie))
        .andExpect(status().isCreated());
  }

  @Test
  void 같은_멱등_키로_다시_보내면_기록은_하나다() throws Exception {
    saveProfile(property);
    String body = confirmBody(property, channel);
    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(
              jsonPostAs("/api/ad-postings", body, agentCookie).header("Idempotency-Key", "ad-1"))
          .andExpect(status().isCreated());
    }
    assertThat(count("ad_posting")).isEqualTo(1);
  }

  @Test
  void 가격이_바뀌면_고칠_업무가_생기고_다시_게시하면_끝난다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    changeRent(700_000);
    assertThat(statusOf(posting)).isEqualTo("POSTED FIX PRICE");
    String task = "MANUAL " + agent.membership().getId() + " 광고 고쳐야 함 · 시험 매물";
    assertThat(tasks()).containsExactly("TODO " + task);
    assertError(
            mockMvc.perform(request(posting, "export", "", agentCookie)),
            ErrorCode.AD_EXPORT_BLOCKED)
        .andExpect(jsonPath("$.blockers[0]").value("CONTENT_CHANGED"));

    act(posting, "reconfirm", reconfirmBody(posting), agentCookie);
    act(posting, "export", "", agentCookie);
    assertThat(statusOf(posting)).isEqualTo("POSTED FIX PRICE");
    act(posting, "posted", "{}", agentCookie);
    assertThat(statusOf(posting)).isEqualTo("POSTED NONE ");
    assertThat(tasks()).containsExactly("DONE " + task);
  }

  @Test
  void 가격을_되돌리면_고칠_업무가_저절로_끝난다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    changeRent(700_000);
    changeRent(800_000);
    assertThat(statusOf(posting)).isEqualTo("POSTED NONE ");
    assertThat(tasks()).singleElement().asString().startsWith("DONE ");
  }

  @Test
  void 사용자가_지운_업무는_같은_이유로_다시_만들지_않는다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    changeRent(700_000);
    jdbcTemplate.update("DELETE FROM task WHERE office_id = ?", officeId);
    changeRent(600_000);
    assertThat(tasks()).isEmpty();
    ok(
        jsonPatchAs(
            "/api/properties/" + property + "/offers/" + offerId(),
            "{\"status\":\"WITHDRAWN\"}",
            agentCookie,
            propertyVersion(property)));
    assertThat(statusOf(posting)).isEqualTo("POSTED TAKE_DOWN OFFER_CLOSED");
    assertThat(tasks()).singleElement().asString().contains("광고 내려야 함");
  }

  private long offerId() {
    return jdbcTemplate.queryForObject(
        "SELECT max(id) FROM property_offer WHERE property_id = ?", Long.class, property);
  }

  @Test
  void 계약을_체결하면_내려야_할_광고가_되고_내리면_업무가_끝난다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    LocalDate today = LocalDate.now(KST);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties/" + property + "/contracts",
                "{\"dealType\":\"MONTHLY\",\"managingMembershipId\":"
                    + agent.membership().getId()
                    + ",\"signedDate\":\""
                    + today
                    + "\",\"depositAmount\":10000000,\"monthlyRentAmount\":800000,"
                    + "\"leaseStartDate\":\""
                    + today
                    + "\",\"leaseEndDate\":\""
                    + today.plusYears(2)
                    + "\",\"balanceDueDatePendingReason\":\"협의 중\","
                    + "\"sellerLandlordParties\":[{\"name\":\"김임대\"}],"
                    + "\"buyerTenantParties\":[{\"name\":\"이임차\"}]}",
                agentCookie))
        .andExpect(status().isCreated());
    assertThat(statusOf(posting)).isEqualTo("POSTED TAKE_DOWN OFFER_CLOSED");
    act(posting, "withdrawn", "{\"reason\":\"DEAL_COMPLETED\"}", agentCookie);
    assertThat(tasks()).anyMatch(task -> task.startsWith("DONE") && task.contains("광고 내려야 함"));
  }

  @Test
  void 매물을_보관하면_올린_광고는_내려야_하고_내보낸_적_없는_광고는_취소된다() throws Exception {
    saveProfile(property);
    long live = posted(property, channel);
    long ready = confirmed(property, newChannel("채널 나", "LONG_TEXT"));
    mockMvc
        .perform(deleteAs("/api/properties/" + property, agentCookie))
        .andExpect(status().isNoContent());
    assertThat(statusOf(live)).isEqualTo("POSTED TAKE_DOWN PROPERTY_ARCHIVED");
    assertThat(statusOf(ready)).startsWith("CANCELLED NONE");
    assertError(
        mockMvc.perform(request(live, "export", "", agentCookie)), ErrorCode.AD_EXPORT_BLOCKED);
    ok(
        jsonPostAs("/api/properties/" + property + "/restore", "", agentCookie)
            .header("If-Match", propertyVersion(property)));
    assertThat(statusOf(live)).isEqualTo("POSTED NONE ");
  }

  @Test
  void 임시등록으로_되돌아간_매물은_물리_삭제하지_않고_보관해_광고_기록을_남긴다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    jdbcTemplate.update("DELETE FROM property_owner_occupant WHERE property_id = ?", property);
    changeOwner("registration_stage", "DRAFT");
    mockMvc
        .perform(deleteAs("/api/properties/" + property, agentCookie))
        .andExpect(status().isNoContent());
    assertThat(statusOf(posting)).startsWith("POSTED TAKE_DOWN PROPERTY_ARCHIVED");
  }

  @Test
  void 사무소_정보가_바뀐_광고는_정기_확인이_찾는다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    jdbcTemplate.update("UPDATE office SET address = '서울특별시 시험구 새길 9' WHERE id = ?", officeId);
    assertThat(sync.dueForCheck()).isEmpty();
    jdbcTemplate.update("UPDATE ad_posting SET checked_at = now() - interval '2 hours'");
    sync.dueForCheck().forEach(key -> sync.propertyChanged(key.officeId(), key.propertyId()));
    assertThat(statusOf(posting)).isEqualTo("POSTED FIX OFFICE_ADDRESS");
    assertThat(sync.dueForCheck()).isEmpty();
  }

  @Test
  void 담당자가_바뀌면_열린_업무도_새_담당자에게_간다() throws Exception {
    saveProfile(property);
    posted(property, channel);
    changeRent(700_000);
    ok(
        jsonPatchAs(
            "/api/properties/" + property,
            "{\"managingMembershipId\":" + owner.membership().getId() + "}",
            ownerCookie,
            propertyVersion(property)));
    assertThat(tasks())
        .containsExactly("TODO MANUAL " + owner.membership().getId() + " 광고 고쳐야 함 · 시험 매물");
  }

  @Test
  void 다른_사무소는_아무것도_보거나_바꿀_수_없다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    Cookie stranger = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String url :
        List.of(
            "/api/properties/" + property + "/ad-profile",
            "/api/properties/" + property + "/ad-preview?dealType=MONTHLY",
            "/api/ad-postings/" + posting,
            "/api/ad-postings/" + posting + "/inflows")) {
      assertError(mockMvc.perform(authedGet(url, stranger)), ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertThat(ok(authedGet("/api/ad-postings", stranger)).get("items")).isEmpty();
    assertThat(ok(authedGet("/api/ad-postings?propertyId=" + property, stranger)).get("items"))
        .isEmpty();
    assertThat(ok(authedGet("/api/ad-channels", stranger)).get("channels")).isEmpty();
    for (String action : List.of("export", "cancel", "posted", "withdrawn", "reconfirm")) {
      assertError(
          mockMvc.perform(
              request(posting, action, "{\"reason\":\"OTHER\",\"previewToken\":\"x\"}", stranger)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/properties/" + property + "/ad-profile", profile("가", "나"), stranger, 1)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            jsonPatchAs("/api/ad-channels/" + channel, "{\"active\":false}", stranger, 1)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/ad-channels/" + channel + "/monthly-counts/2027-01",
                "{\"reportedCount\":1}",
                stranger,
                null)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/ad-postings/" + posting + "/inflows",
                "{\"receivedOn\":\"" + LocalDate.now(KST) + "\"}",
                stranger)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(statusOf(posting)).isEqualTo("POSTED NONE ");
  }

  @Test
  void 중개보조원은_쓸_수_없고_채널은_대표만_바꾼다() throws Exception {
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    assertError(mockMvc.perform(authedGet("/api/ad-channels", deputy)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet("/api/ad-postings", deputy)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(authedGet("/api/properties/" + property + "/ad-profile", deputy)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            jsonPostAs("/api/ad-channels", "{\"name\":\"가\",\"format\":\"FIELDS\"}", agentCookie)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/ad-channels/contact", "{\"registeredPhone\":\"02-1\"}", agentCookie, 1)),
        ErrorCode.FORBIDDEN);
    saveProfile(property);
    long posting = confirmed(property, channel);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/memberships/" + agent.membership().getId() + "/suspend",
                "{\"reason\":\"점검\"}",
                ownerCookie))
        .andExpect(status().isOk());
    mockMvc
        .perform(request(posting, "export", "", agentCookie))
        .andExpect(status().is4xxClientError());
    assertThat(statusOf(posting)).isEqualTo("READY NONE ");
  }

  @Test
  void 읽기_전용_사무소는_보기만_하고_광고를_바꾸지_못한다() throws Exception {
    saveProfile(property);
    long posting = confirmed(property, channel);
    String body = confirmBody(property, channel);
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO',"
            + " 'PAST_DUE_RESTRICTED')",
        officeId);
    assertError(
        mockMvc.perform(jsonPostAs("/api/ad-postings", body, agentCookie)),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
    assertError(
        mockMvc.perform(request(posting, "export", "", agentCookie)),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
    assertError(
        mockMvc.perform(
            jsonPatchAs("/api/ad-channels/" + channel, "{\"active\":false}", ownerCookie, 1)),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/properties/" + property + "/ad-profile", profile("가", "나"), agentCookie, 1)),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
    ok(authedGet("/api/ad-postings/" + posting, agentCookie));
    ok(authedGet("/api/ad-channels", agentCookie));
  }

  @Test
  void 버전이_다르면_덮어쓰지_않는다() throws Exception {
    saveProfile(property);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/properties/" + property + "/ad-profile", profile("가", "나"), agentCookie, 9)),
        ErrorCode.VERSION_CONFLICT);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/ad-channels/contact",
                "{\"registeredPhone\":\"02-555-0200\"}",
                ownerCookie,
                9)),
        ErrorCode.VERSION_CONFLICT);
    assertError(
        mockMvc.perform(
            jsonPatchAs("/api/ad-channels/" + channel, "{\"active\":false}", ownerCookie, 9)),
        ErrorCode.VERSION_CONFLICT);
    long posting = confirmed(property, channel);
    assertError(
        mockMvc.perform(
            jsonPostAs("/api/ad-postings/" + posting + "/export", "", agentCookie)
                .header("If-Match", 9)),
        ErrorCode.VERSION_CONFLICT);
  }

  @Test
  void 끈_채널에는_새로_올리지_못하고_잘못된_주소는_받지_않는다() throws Exception {
    saveProfile(property);
    long posting = confirmed(property, channel);
    act(posting, "export", "", agentCookie);
    for (String url :
        List.of("javascript:alert(1)", "ftp://example.com", "https://a:b@example.com")) {
      assertFieldError(
          mockMvc.perform(
              request(posting, "posted", "{\"externalUrl\":\"" + url + "\"}", agentCookie)),
          "externalUrl",
          "INVALID_FORMAT");
    }
    ok(jsonPatchAs("/api/ad-channels/" + channel, "{\"active\":false}", ownerCookie, 1));
    assertError(
        mockMvc.perform(request(posting, "export", "", agentCookie)), ErrorCode.INVALID_TRANSITION);
    act(posting, "posted", "{}", agentCookie);
    act(posting, "withdrawn", "{\"reason\":\"CHANNEL_EXPIRED\"}", agentCookie);
    assertError(
        mockMvc.perform(
            jsonPostAs("/api/ad-postings", confirmBody(property, channel), agentCookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 채널이_알려_준_문의_수와_기록한_유입을_견준다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    long person = insertCustomer(officeId, agent.membership().getId(), "문의 고객");
    LocalDate today = LocalDate.now(KST);
    String url = "/api/ad-postings/" + posting + "/inflows";
    for (String customer : List.of("null", String.valueOf(person))) {
      mockMvc
          .perform(
              jsonPostAs(
                  url,
                  "{\"receivedOn\":\"" + today + "\",\"customerId\":" + customer + "}",
                  agentCookie))
          .andExpect(status().isCreated());
    }
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(url, "{\"receivedOn\":\"" + today.plusDays(1) + "\"}", agentCookie)),
        "receivedOn",
        "OUT_OF_RANGE");
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    long foreign =
        insertCustomer(stranger.office().getId(), stranger.membership().getId(), "다른 고객");
    assertError(
        mockMvc.perform(
            jsonPostAs(
                url,
                "{\"receivedOn\":\"" + today + "\",\"customerId\":" + foreign + "}",
                agentCookie)),
        ErrorCode.RESOURCE_NOT_FOUND);

    String month = YearMonth.from(today).toString();
    ok(
        jsonPutAs(
            "/api/ad-channels/" + channel + "/monthly-counts/" + month,
            "{\"reportedCount\":5}",
            agentCookie,
            null));
    JsonNode item =
        ok(authedGet("/api/ad-channels/reconciliation?month=" + month, agentCookie))
            .get("items")
            .get(0);
    assertThat(item.get("reportedCount").intValue()).isEqualTo(5);
    assertThat(item.get("recordedCount").intValue()).isEqualTo(2);
    assertThat(item.get("linkedCustomerCount").intValue()).isEqualTo(1);
    assertThat(item.get("difference").intValue()).isEqualTo(3);

    jdbcTemplate.update("DELETE FROM customer WHERE id = ?", person);
    JsonNode inflows = ok(authedGet(url + "?size=1", agentCookie));
    assertThat(inflows.get("items").get(0).get("customerId").isNull()).isTrue();
    assertThat(inflows.get("nextCursor").isNull()).isFalse();
    mockMvc
        .perform(
            deleteAs(
                url + "/" + inflows.get("items").get(0).get("inflowId").longValue(), agentCookie))
        .andExpect(status().isNoContent());
    assertThat(count("ad_inflow")).isEqualTo(1);
  }

  @Test
  void 목록은_조건으로_거르고_커서로_넘긴다() throws Exception {
    saveProfile(property);
    long first = posted(property, channel);
    long second = confirmed(property, newChannel("채널 나", "LONG_TEXT"));
    JsonNode page = ok(authedGet("/api/ad-postings?size=1", agentCookie));
    assertThat(page.get("items").get(0).get("postingId").longValue()).isEqualTo(second);
    JsonNode next =
        ok(
            authedGet(
                "/api/ad-postings?size=1&cursor=" + page.get("nextCursor").longValue(),
                agentCookie));
    assertThat(next.get("items").get(0).get("postingId").longValue()).isEqualTo(first);
    assertThat(next.get("nextCursor").isNull()).isTrue();
    changeRent(700_000);
    assertThat(
            ok(authedGet("/api/ad-postings?attention=FIX", agentCookie))
                .get("items")
                .get(0)
                .get("postingId")
                .longValue())
        .isEqualTo(first);
    assertThat(
            ok(authedGet("/api/ad-postings?state=READY&channelId=" + channel, agentCookie))
                .get("items"))
        .isEmpty();
    assertFieldError(
        mockMvc.perform(authedGet("/api/ad-postings?state=NOPE", agentCookie)),
        "state",
        "NOT_ALLOWED");
    mockMvc
        .perform(authedGet("/api/ad-postings?size=51", agentCookie))
        .andExpect(status().isBadRequest());
  }

  @Test
  void 사무소_파기는_광고_자료를_모두_지우고_다른_사무소는_남긴다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/ad-postings/" + posting + "/inflows",
                "{\"receivedOn\":\"" + LocalDate.now(KST) + "\"}",
                agentCookie))
        .andExpect(status().isCreated());
    ok(
        jsonPutAs(
            "/api/ad-channels/" + channel + "/monthly-counts/2027-01",
            "{\"reportedCount\":5}",
            agentCookie,
            null));
    changeRent(700_000);
    var other = newStaff(OfficeMembershipRole.OWNER);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/ad-channels", "{\"name\":\"가\",\"format\":\"FIELDS\"}", cookieOf(other)))
        .andExpect(status().isCreated());

    purger.execute(officeId, Instant.now());

    for (String table :
        List.of(
            "ad_contact",
            "ad_channel",
            "property_ad_profile",
            "ad_posting",
            "ad_posting_event",
            "ad_inflow",
            "ad_channel_month",
            "task",
            "property")) {
      assertThat(count(table)).as(table).isZero();
    }
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM ad_channel", Long.class))
        .isEqualTo(1);
  }
}
