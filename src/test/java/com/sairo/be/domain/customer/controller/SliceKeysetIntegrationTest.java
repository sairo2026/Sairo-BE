package com.sairo.be.domain.customer.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.SliceCursor;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class SliceKeysetIntegrationTest extends CustomerIntegrationTestBase {

  private static final String[] SORTS = {
    null, "updatedAt,asc", "createdAt,desc", "createdAt,asc", "name,asc", "name,desc"
  };

  private void seed(long office, long manager) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, created_at, updated_at)"
            + " SELECT ?, CASE g % 5 WHEN 0 THEN '가나다 ' || g WHEN 1 THEN 'Abc ' || g"
            + " WHEN 2 THEN 'abc ' || g WHEN 3 THEN '한글 ' || g ELSE ' 공백 ' || g END, ?,"
            + " 'test', 'test', current_date + 30,"
            + " timestamptz '2026-01-01 00:00:00+00' + ((g / 7) * interval '1 second')"
            + " + ((g % 3) * interval '1 microsecond'),"
            + " timestamptz '2026-02-01 00:00:00+00' + ((g / 11) * interval '1 second')"
            + " + ((g % 2) * interval '1 microsecond')"
            + " FROM generate_series(1, 137) g",
        office, manager);
  }

  private static int allowedSize(int size) {
    assertThat(size).as("slice 시험은 허용 size 25·50·100만 쓴다").isIn(25, 50, 100);
    return size;
  }

  private static JsonNode consistent(JsonNode page) {
    if (page.get("items").size() > 0) {
      assertThat(page.get("hasPrevious").asBoolean())
          .as("비어 있지 않은 쪽의 hasPrevious와 prevCursor")
          .isEqualTo(!page.get("prevCursor").isNull());
      assertThat(page.get("hasNext").asBoolean())
          .as("비어 있지 않은 쪽의 hasNext와 nextCursor")
          .isEqualTo(!page.get("nextCursor").isNull());
    }
    return page;
  }

  private JsonNode slice(Cookie cookie, String sort, String keyword, int size, String extra)
      throws Exception {
    allowedSize(size);
    String criteria =
        "{\"sort\":"
            + (sort == null ? "null" : "\"" + sort + "\"")
            + (keyword == null ? "" : ",\"keyword\":\"" + keyword + "\"")
            + "}";
    String body = "{\"criteria\":" + criteria + ",\"size\":" + size + extra + "}";
    return consistent(
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/customers/slice", body, cookie))
                .andExpect(status().isOk())
                .andReturn()));
  }

  private JsonNode offsetPage(Cookie cookie, String sort, String keyword, int size, int page)
      throws Exception {
    var request =
        get("/api/customers").cookie(cookie).param("page", "" + page).param("size", "" + size);
    if (sort != null) {
      request = request.param("sort", sort);
    }
    if (keyword != null) {
      request = request.param("keyword", keyword);
    }
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private static List<Long> ids(JsonNode page) {
    List<Long> ids = new ArrayList<>();
    page.get("items").forEach(item -> ids.add(item.get("customerId").asLong()));
    return ids;
  }

  private List<Long> oracle(Cookie cookie, String sort, String keyword, int size) throws Exception {
    List<Long> all = new ArrayList<>();
    for (int page = 0; ; page++) {
      JsonNode current = offsetPage(cookie, sort, keyword, size, page);
      all.addAll(ids(current));
      if (!current.get("hasNext").asBoolean()) {
        return all;
      }
    }
  }

  @Test
  void 정렬_다섯_종류_모두_cursor_순회가_쪽_번호_순회와_같고_중복과_누락이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    for (String sort : SORTS) {
      for (String keyword : new String[] {null, "abc"}) {
        List<Long> expected = oracle(cookie, sort, keyword, 25);
        List<Long> walked = new ArrayList<>();
        JsonNode current = slice(cookie, sort, keyword, 25, "");
        walked.addAll(ids(current));
        while (current.get("hasNext").asBoolean()) {
          assertThat(current.get("nextCursor").asString()).isNotBlank();
          current =
              slice(
                  cookie,
                  sort,
                  keyword,
                  25,
                  ",\"cursor\":\"" + current.get("nextCursor").asString() + "\"");
          walked.addAll(ids(current));
          assertThat(current.get("hasPrevious").asBoolean()).isTrue();
        }
        assertThat(walked).as("정렬 %s 키워드 %s", sort, keyword).containsExactlyElementsOf(expected);
        assertThat(walked).doesNotHaveDuplicates();
        assertThat(current.get("nextCursor").isNull()).isTrue();
      }
    }
  }

  @Test
  void 앞으로_이동하는_cursor는_이전_쪽을_그대로_되돌리고_첫_쪽에서는_hasPrevious가_거짓이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    for (String sort : SORTS) {
      JsonNode first = slice(cookie, sort, null, 25, "");
      assertThat(first.get("hasPrevious").asBoolean()).isFalse();
      assertThat(first.get("prevCursor").isNull()).isTrue();
      JsonNode second =
          slice(
              cookie, sort, null, 25, ",\"cursor\":\"" + first.get("nextCursor").asString() + "\"");
      JsonNode third =
          slice(
              cookie,
              sort,
              null,
              25,
              ",\"cursor\":\"" + second.get("nextCursor").asString() + "\"");
      JsonNode back =
          slice(
              cookie, sort, null, 25, ",\"cursor\":\"" + third.get("prevCursor").asString() + "\"");
      assertThat(ids(back)).as("정렬 %s", sort).containsExactlyElementsOf(ids(second));
      assertThat(back.get("hasNext").asBoolean()).isTrue();
      assertThat(back.get("hasPrevious").asBoolean()).isTrue();
      JsonNode backToFirst =
          slice(
              cookie, sort, null, 25, ",\"cursor\":\"" + back.get("prevCursor").asString() + "\"");
      assertThat(ids(backToFirst)).containsExactlyElementsOf(ids(first));
      assertThat(backToFirst.get("hasPrevious").asBoolean()).isFalse();
      assertThat(backToFirst.get("prevCursor").isNull()).isTrue();
      assertThat(backToFirst.get("hasNext").asBoolean()).isTrue();
    }
  }

  @Test
  void 끝으로_이동하면_마지막_쪽을_정렬_순서대로_돌려주고_거기서_이전으로_거슬러_갈_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    for (String sort : SORTS) {
      List<Long> expected = oracle(cookie, sort, null, 25);
      JsonNode last = slice(cookie, sort, null, 25, ",\"edge\":\"LAST\"");
      List<Long> tail = expected.subList(expected.size() - 25, expected.size());
      assertThat(ids(last)).as("정렬 %s", sort).containsExactlyElementsOf(tail);
      assertThat(last.get("hasNext").asBoolean()).isFalse();
      assertThat(last.get("nextCursor").isNull()).isTrue();
      assertThat(last.get("hasPrevious").asBoolean()).isTrue();
      JsonNode before =
          slice(
              cookie, sort, null, 25, ",\"cursor\":\"" + last.get("prevCursor").asString() + "\"");
      assertThat(ids(before))
          .containsExactlyElementsOf(expected.subList(expected.size() - 50, expected.size() - 25));
      assertThat(before.get("hasNext").asBoolean()).isTrue();
    }
  }

  @Test
  void 쪽_크기와_행_수가_같거나_하나_더_많은_경계에서_hasNext와_hasPrevious가_정확하다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    JsonNode all = slice(cookie, null, null, 100, ",\"edge\":\"LAST\"");
    assertThat(all.get("items").size()).isEqualTo(100);
    jdbcTemplate.update(
        "DELETE FROM customer WHERE office_id = ? AND id NOT IN (SELECT id FROM customer"
            + " WHERE office_id = ? ORDER BY id LIMIT 50)",
        owner.office().getId(),
        owner.office().getId());
    JsonNode exact = slice(cookie, null, null, 50, "");
    assertThat(exact.get("items").size()).isEqualTo(50);
    assertThat(exact.get("hasNext").asBoolean()).isFalse();
    assertThat(exact.get("hasPrevious").asBoolean()).isFalse();
    JsonNode exactLast = slice(cookie, null, null, 50, ",\"edge\":\"LAST\"");
    assertThat(exactLast.get("hasPrevious").asBoolean()).isFalse();
    assertThat(exactLast.get("hasNext").asBoolean()).isFalse();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) VALUES (?, '경계 하나 더', ?, 'test', 'test', current_date + 30)",
        owner.office().getId(),
        owner.membership().getId());
    JsonNode oneMore = slice(cookie, null, null, 50, "");
    assertThat(oneMore.get("items").size()).isEqualTo(50);
    assertThat(oneMore.get("hasNext").asBoolean()).isTrue();
    JsonNode oneMoreTail =
        slice(
            cookie, null, null, 50, ",\"cursor\":\"" + oneMore.get("nextCursor").asString() + "\"");
    assertThat(oneMoreTail.get("items").size()).isEqualTo(1);
    assertThat(oneMoreTail.get("hasNext").asBoolean()).isFalse();
    assertThat(oneMoreTail.get("hasPrevious").asBoolean()).isTrue();
    JsonNode small = slice(cookie, null, null, 25, ",\"edge\":\"LAST\"");
    assertThat(small.get("hasPrevious").asBoolean()).isTrue();
    JsonNode empty = slice(cookie, null, "없는검색어", 50, ",\"edge\":\"LAST\"");
    assertThat(empty.get("items").size()).isZero();
    assertThat(empty.get("hasNext").asBoolean()).isFalse();
    assertThat(empty.get("hasPrevious").asBoolean()).isFalse();
  }

  @Test
  void 변조한_cursor는_사무소와_권한을_넘지_못하고_다른_사무소_행을_돌려주지_않는다() throws Exception {
    var first = newStaff(OfficeMembershipRole.OWNER);
    var second = newStaff(OfficeMembershipRole.OWNER);
    seed(first.office().getId(), first.membership().getId());
    seed(second.office().getId(), second.membership().getId());
    Cookie cookie = cookieOf(first);
    JsonNode page = slice(cookie, null, null, 25, "");
    String cursor = page.get("nextCursor").asString();
    long secondOfficeId =
        jdbcTemplate.queryForObject(
            "SELECT min(id) FROM customer WHERE office_id = ?",
            Long.class,
            second.office().getId());
    String[] parts = cursor.split("\\.");
    parts[5] = Long.toString(secondOfficeId);
    JsonNode tampered =
        slice(cookie, null, null, 25, ",\"cursor\":\"" + String.join(".", parts) + "\"");
    assertThat(ids(tampered)).isNotEmpty();
    for (Long id : ids(tampered)) {
      Long office =
          jdbcTemplate.queryForObject(
              "SELECT office_id FROM customer WHERE id = ?", Long.class, id);
      assertThat(office).isEqualTo(first.office().getId());
    }
  }

  @Test
  void 올바르지_않은_cursor와_배타_조합은_400_INVALID_REQUEST이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    String valid = slice(cookie, null, null, 25, "").get("nextCursor").asString();
    String[] bodies = {
      "{\"criteria\":{},\"cursor\":\"x\"}",
      "{\"criteria\":{},\"cursor\":\"" + "A".repeat(SliceCursor.MAX_LENGTH + 1) + "\"}",
      "{\"criteria\":{},\"cursor\":\"" + valid + "\",\"page\":1}",
      "{\"criteria\":{},\"cursor\":\"" + valid + "\",\"edge\":\"LAST\"}",
      "{\"criteria\":{},\"edge\":\"FIRST\"}",
      "{\"criteria\":{},\"edge\":\"LAST\",\"page\":2}",
      "{\"criteria\":{},\"cursor\":\"\\u0000\"}",
      "{\"criteria\":{\"sort\":\"name,asc\"},\"cursor\":\"" + valid + "\"}"
    };
    for (String body : bodies) {
      JsonNode error =
          AuthFlowSupport.json(
              mockMvc
                  .perform(jsonPostAs("/api/customers/slice", body, cookie))
                  .andExpect(status().isBadRequest())
                  .andReturn());
      assertThat(error.get("code").asString()).isEqualTo("INVALID_REQUEST");
      assertThat(error.get("fieldErrors").size()).isEqualTo(1);
      String field = error.get("fieldErrors").get(0).get("field").asString();
      assertThat(field)
          .isEqualTo(body.contains("\"edge\"") && !body.contains("\"cursor\"") ? "edge" : "cursor");
    }
  }

  @Test
  void 매우_긴_이름과_같은_시각이_많은_행도_쪽_경계에서_누락되지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, created_at, updated_at) SELECT ?, repeat('가', 99) || (g % 10),"
            + " ?, 'test', 'test', current_date + 30, timestamptz '2026-03-01 00:00:00.123456+00',"
            + " timestamptz '2026-03-01 00:00:00.123456+00' FROM generate_series(1, 90) g",
        owner.office().getId(), owner.membership().getId());
    for (String sort : SORTS) {
      List<Long> expected = oracle(cookie, sort, null, 25);
      List<Long> walked = new ArrayList<>();
      JsonNode current = slice(cookie, sort, null, 25, "");
      walked.addAll(ids(current));
      while (current.get("hasNext").asBoolean()) {
        assertThat(current.get("nextCursor").asString().length()).isLessThanOrEqualTo(512);
        current =
            slice(
                cookie,
                sort,
                null,
                25,
                ",\"cursor\":\"" + current.get("nextCursor").asString() + "\"");
        walked.addAll(ids(current));
      }
      assertThat(walked).as("정렬 %s", sort).containsExactlyElementsOf(expected);
    }
  }

  @Test
  void 지원하는_정렬_열은_모두_NOT_NULL이다() {
    for (String table : new String[] {"customer", "property"}) {
      for (String column : new String[] {"name", "created_at", "updated_at"}) {
        String nullable =
            jdbcTemplate.queryForObject(
                "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public'"
                    + " AND table_name = ? AND column_name = ?",
                String.class,
                table,
                column);
        assertThat(nullable).as("%s.%s", table, column).isEqualTo("NO");
      }
    }
  }

  private JsonNode sliceCriteria(Cookie cookie, String criteria, int size, String extra)
      throws Exception {
    allowedSize(size);
    String body = "{\"criteria\":" + criteria + ",\"size\":" + size + extra + "}";
    return consistent(
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/customers/slice", body, cookie))
                .andExpect(status().isOk())
                .andReturn()));
  }

  private List<Long> oracleFor(
      Cookie cookie, String role, boolean archived, String sort, String keyword, int size)
      throws Exception {
    List<Long> all = new ArrayList<>();
    for (int page = 0; ; page++) {
      var request =
          get("/api/customers").cookie(cookie).param("page", "" + page).param("size", "" + size);
      if (role != null) {
        request = request.param("role", role);
      }
      if (archived) {
        request = request.param("archived", "true");
      }
      if (sort != null) {
        request = request.param("sort", sort);
      }
      if (keyword != null) {
        request = request.param("keyword", keyword);
      }
      JsonNode current =
          AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
      all.addAll(ids(current));
      if (!current.get("hasNext").asBoolean()) {
        return all;
      }
    }
  }

  private int assertWalkMatches(
      Cookie cookie, String role, boolean archived, String sort, String keyword, int size)
      throws Exception {
    String criteria =
        "{\"sort\":"
            + (sort == null ? "null" : "\"" + sort + "\"")
            + (role == null ? "" : ",\"role\":\"" + role + "\"")
            + (archived ? ",\"archived\":true" : "")
            + (keyword == null ? "" : ",\"keyword\":\"" + keyword + "\"")
            + "}";
    List<Long> expected = oracleFor(cookie, role, archived, sort, keyword, size);
    List<Long> walked = new ArrayList<>();
    JsonNode current = sliceCriteria(cookie, criteria, size, "");
    walked.addAll(ids(current));
    while (current.get("hasNext").asBoolean()) {
      current =
          sliceCriteria(
              cookie,
              criteria,
              size,
              ",\"cursor\":\"" + current.get("nextCursor").asString() + "\"");
      walked.addAll(ids(current));
    }
    String label = role + "/" + archived + "/" + sort + "/" + keyword;
    assertThat(walked).as(label).containsExactlyElementsOf(expected);
    assertThat(walked).doesNotHaveDuplicates();
    if (!expected.isEmpty()) {
      JsonNode last = sliceCriteria(cookie, criteria, size, ",\"edge\":\"LAST\"");
      assertThat(ids(last))
          .as(label + " LAST")
          .containsExactlyElementsOf(
              expected.subList(expected.size() - ids(last).size(), expected.size()));
      assertThat(ids(last).size()).isLessThanOrEqualTo(size);
      assertThat(ids(last)).as(label + " LAST 건수").hasSize(Math.min(size, expected.size()));
    }
    return expected.size();
  }

  @Test
  void 역할_필터와_보관_목록과_숫자_키워드에서도_cursor_순회가_쪽_번호_순회와_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    jdbcTemplate.update(
        "UPDATE customer SET deleted_at = now() WHERE office_id = ? AND id % 4 = 0",
        owner.office().getId());
    for (String sort : new String[] {null, "createdAt,asc", "name,desc"}) {
      for (String keyword : new String[] {null, "1", "13"}) {
        assertWalkMatches(cookie, "OTHER", false, sort, keyword, 25);
        assertWalkMatches(cookie, null, true, sort, keyword, 25);
        assertWalkMatches(cookie, null, false, sort, keyword, 25);
      }
    }
  }

  @Test
  void 두_자리_숫자_키워드의_전화번호_일치는_색인_걷기에서도_자릿수_쌍_함수와_같은_행을_고른다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, phone, secondary_phone, managing_membership_id,"
            + " data_source, data_purpose, retention_until, created_at, updated_at) SELECT ?,"
            + " '번호 시험 ' || g, CASE g % 8 WHEN 0 THEN '010-12' || lpad((g % 100)::text, 2, '0')"
            + " || '-0000' WHEN 1 THEN '+82 10 1 2' || g WHEN 2 THEN '(02) 1-2-' || g WHEN 3 THEN"
            + " '010' || g || '12' WHEN 4 THEN '010-21' || g WHEN 5 THEN 'x1y2z' || g WHEN 6 THEN"
            + " NULL ELSE '' END, CASE WHEN g % 5 = 0 THEN '02-12-' || g END, ?, 'test', 'test',"
            + " current_date + 30, timestamptz '2026-04-01 00:00:00+00' + (g * interval '1"
            + " second'), timestamptz '2026-05-01 00:00:00+00' + ((g / 3) * interval '1 second')"
            + " FROM generate_series(1, 12000) g",
        office, owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, phone, managing_membership_id, data_source,"
            + " data_purpose, retention_until, created_at, updated_at) SELECT ?, '특수 ' || v.n,"
            + " v.p, ?, 'test', 'test', current_date + 30, timestamptz '2026-06-01 00:00:00+00'"
            + " + (v.n * interval '1 second'), timestamptz '2026-07-01 00:00:00+00' + (v.n *"
            + " interval '1 second') FROM (VALUES (1, '010-1' || chr(65298) || '-34'), (2,"
            + " chr(65297) || chr(65298)), (3, '1' || chr(10) || '2'), (4, '1' || chr(1634)),"
            + " (5, '0101' || chr(1633) || '2'), (6, 'x1' || chr(13) || chr(10) || '2'), (7, '1'"
            + " || chr(8232) || '2'), (8, '1' || chr(160) || '2'), (9, '1' || chr(65298) || '2'),"
            + " (10, '11' || chr(10) || '2')) AS v(n, p)",
        office,
        owner.membership().getId());
    List<Long> expected =
        jdbcTemplate.queryForList(
            "SELECT id FROM customer c WHERE office_id = ? AND deleted_at IS NULL AND NOT EXISTS"
                + " (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND"
                + " (lower(name) LIKE '%번호 12%' OR customer_phone_digit_pairs(phone) @>"
                + " ARRAY[12::smallint] OR customer_phone_digit_pairs(secondary_phone) @>"
                + " ARRAY[12::smallint]) ORDER BY updated_at DESC, id DESC",
            Long.class, office);
    assertThat(expected.size()).isGreaterThan(5_000);
    List<Long> walked = new ArrayList<>();
    JsonNode current = slice(cookie, null, "번호 12", 100, "");
    walked.addAll(ids(current));
    while (current.get("hasNext").asBoolean()) {
      current =
          slice(
              cookie,
              null,
              "번호 12",
              100,
              ",\"cursor\":\"" + current.get("nextCursor").asString() + "\"");
      walked.addAll(ids(current));
    }
    assertThat(walked).containsExactlyElementsOf(expected);
  }

  @Test
  void 일치가_5000건을_넘는_키워드도_색인을_걸어_cursor로_끝까지_순회한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, created_at, updated_at) SELECT ?, '대량 고객 ' || g, ?, 'test',"
            + " 'test', current_date + 30, timestamptz '2026-04-01 00:00:00+00' + (g * interval"
            + " '1 second'), timestamptz '2026-05-01 00:00:00+00' + ((g / 3) * interval '1 second')"
            + " FROM generate_series(1, 6200) g",
        owner.office().getId(),
        owner.membership().getId());
    for (String sort : new String[] {null, "createdAt,asc", "name,asc"}) {
      assertWalkMatches(cookie, null, false, sort, "대량", 100);
      assertWalkMatches(cookie, "OTHER", false, sort, "대량", 100);
    }
  }

  @Test
  void 이동하는_사이_행이_지워져_쪽이_비면_hasNext는_거짓이고_hasPrevious만_참이며_표지가_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    JsonNode first = slice(cookie, "createdAt,asc", null, 25, "");
    JsonNode last = slice(cookie, "createdAt,asc", null, 25, ",\"edge\":\"LAST\"");
    String cursor = last.get("nextCursor").isNull() ? null : last.get("nextCursor").asString();
    assertThat(cursor).isNull();
    String afterFirst = first.get("nextCursor").asString();
    jdbcTemplate.update(
        "DELETE FROM customer WHERE office_id = ? AND id NOT IN (SELECT id FROM customer WHERE"
            + " office_id = ? ORDER BY created_at LIMIT 25)",
        owner.office().getId(),
        owner.office().getId());
    JsonNode empty = slice(cookie, "createdAt,asc", null, 25, ",\"cursor\":\"" + afterFirst + "\"");
    assertThat(empty.get("items").size()).isZero();
    assertThat(empty.get("hasNext").asBoolean()).isFalse();
    assertThat(empty.get("hasPrevious").asBoolean()).isTrue();
    assertThat(empty.get("nextCursor").isNull()).isTrue();
    assertThat(empty.get("prevCursor").isNull()).isTrue();
  }

  @Test
  void 이모지로_이루어진_가장_긴_이름도_서버가_낸_cursor를_다음_요청이_받아들인다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, repeat('😀', 99) || chr(65 + g % 26), ?, 'test', 'test',"
            + " current_date + 30 FROM generate_series(1, 60) g",
        owner.office().getId(), owner.membership().getId());
    JsonNode page = slice(cookie, "name,asc", null, 25, "");
    String cursor = page.get("nextCursor").asString();
    assertThat(cursor.length()).isLessThanOrEqualTo(640);
    JsonNode next = slice(cookie, "name,asc", null, 25, ",\"cursor\":\"" + cursor + "\"");
    assertThat(next.get("items").size()).isEqualTo(25);
    assertThat(oracle(cookie, "name,asc", null, 25))
        .containsExactlyElementsOf(walkAll(cookie, "name,asc"));
  }

  private List<Long> walkAll(Cookie cookie, String sort) throws Exception {
    List<Long> walked = new ArrayList<>();
    JsonNode current = slice(cookie, sort, null, 25, "");
    walked.addAll(ids(current));
    while (current.get("hasNext").asBoolean()) {
      current =
          slice(
              cookie,
              sort,
              null,
              25,
              ",\"cursor\":\"" + current.get("nextCursor").asString() + "\"");
      walked.addAll(ids(current));
    }
    return walked;
  }

  @Test
  void 수요_소유자_입주자_역할과_병합_고객이_있어도_cursor_순회가_쪽_번호_순회와_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long membership = owner.membership().getId();
    seed(office, membership);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) SELECT id, 'SALE' FROM"
            + " customer WHERE office_id = ? AND id % 6 = 0",
        office);
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage)
        VALUES (?, ?, '관계 시험 매물', '서울시', 'VACANT', ?, 'ACTIVE')
        """,
        office,
        categoryIdOf("APARTMENT"),
        membership);
    long property =
        jdbcTemplate.queryForObject(
            "SELECT id FROM property WHERE office_id = ? AND name = '관계 시험 매물'",
            Long.class,
            office);
    jdbcTemplate.update(
        "INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role,"
            + " start_date) SELECT ?, ?, id, 'OWNER', DATE '2024-01-01' FROM customer WHERE"
            + " office_id = ? AND id % 7 = 0",
        office, property, office);
    jdbcTemplate.update(
        "INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role,"
            + " start_date) SELECT ?, ?, id, 'OCCUPANT', DATE '2024-01-01' FROM customer WHERE"
            + " office_id = ? AND id % 5 = 0",
        office, property, office);
    long primary =
        jdbcTemplate.queryForObject(
            "SELECT min(id) FROM customer WHERE office_id = ?", Long.class, office);
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) SELECT ?, id, ? FROM customer WHERE office_id = ? AND"
            + " id <> ? AND id % 11 = 0",
        primary, membership, office, primary);
    for (String role : new String[] {"DEMAND", "OWNER", "OCCUPANT", "OTHER"}) {
      for (String sort : new String[] {null, "createdAt,asc", "name,asc"}) {
        for (String keyword : new String[] {null, "1", "13"}) {
          int matched = assertWalkMatches(cookie, role, false, sort, keyword, 25);
          if (keyword == null) {
            assertThat(matched)
                .as("%s/%s 키워드 없는 목록이 비어 있으면 순회 시험이 의미가 없다", role, sort)
                .isGreaterThan(0);
          }
        }
      }
    }
  }
}
