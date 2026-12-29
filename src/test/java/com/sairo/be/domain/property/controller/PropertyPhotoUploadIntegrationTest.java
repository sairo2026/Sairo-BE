package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PhotoSanitizerTest;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class PropertyPhotoUploadIntegrationTest extends PropertyIntegrationTestBase {
  private static final int PART = 3 * 1024 * 1024;
  private static final int SIZE = 4_000_001;
  private final String key = UUID.randomUUID().toString();

  private MockHttpServletRequestBuilder request(long property, String route) {
    return post("/api/properties/" + property + "/photos/uploads/" + route)
        .header("Idempotency-Key", key);
  }

  private MockHttpServletRequestBuilder part(long property, int index, byte[] content) {
    return request(property, "parts/" + index)
        .queryParam("size", Integer.toString(content.length))
        .contentType(MediaType.APPLICATION_OCTET_STREAM)
        .content(
            Arrays.copyOfRange(
                content, index * PART, Math.min(content.length, (index + 1) * PART)));
  }

  private MockHttpServletRequestBuilder complete(long property, byte[] content) throws Exception {
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    return request(property, "complete")
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            "{\"size\":"
                + content.length
                + ",\"sha256\":\""
                + hash
                + "\",\"description\":\"거실\",\"sortOrder\":7}");
  }

  private void transfer(long id, Cookie cookie, byte[] content) throws Exception {
    for (int i = 0; i * PART < content.length; i++) {
      mockMvc.perform(withSession(part(id, i, content), cookie)).andExpect(status().isNoContent());
    }
  }

  private JsonNode confirm(long id, Cookie cookie, byte[] content) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(withSession(complete(id, content), cookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  @Test
  void 원본을_검증하고_완료_응답_유실과_재전송에도_한_행과_사진_ID만_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long id = createProperty(cookie, "분할", categoryIdOf("OFFICETEL"));
    byte[] jpeg = PhotoSanitizerTest.jpegWithExif();
    byte[] content = Arrays.copyOf(jpeg, 10 * 1024 * 1024);
    transfer(id, cookie, content);
    var first = confirm(id, cookie, content);
    var replay = confirm(id, cookie, content);
    assertThat(replay.get("photoId")).isEqualTo(first.get("photoId"));
    assertThat(replay.get("description").asString()).isEqualTo("거실");
    assertThat(replay.get("sortOrder").intValue()).isEqualTo(7);
    assertThat(replay.get("url").asString()).isNotBlank();
    // 교체된 API 슬롯으로 원본을 다시 보내도 동일 요청은 다시 등록하지 않는다.
    transfer(id, cookie, content);
    assertThat(confirm(id, cookie, content).get("photoId")).isEqualTo(first.get("photoId"));
    mockMvc.perform(withSession(request(id, "cancel"), cookie)).andExpect(status().isNoContent());
    assertThat(first.get("objectKey").asString())
        .isEqualTo("photo-" + first.get("photoId").longValue());
    String stored =
        jdbcTemplate.queryForObject(
            "SELECT object_key FROM property_photo WHERE id = ?",
            String.class,
            first.get("photoId").longValue());
    assertThat(objectStorage.find(stored).orElseThrow())
        .isEqualTo(com.sairo.be.domain.property.service.PhotoSanitizer.sanitize(jpeg).content());
    assertThat(propertyVersion(id)).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property_photo WHERE property_id = ?", Integer.class, id))
        .isOne();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT response_body::text FROM idempotency_record WHERE membership_id = ? AND"
                    + " operation = 'property-photo-upload' AND idempotency_key = ?",
                String.class,
                owner.membership().getId(),
                key))
        .isEqualTo(Long.toString(first.get("photoId").longValue()));
    content[content.length - 1] = 7;
    assertError(
        mockMvc.perform(withSession(complete(id, content), cookie)), ErrorCode.INVALID_REQUEST);
    content[content.length - 1] = 0;
    mockMvc
        .perform(
            deleteAs(
                "/api/properties/"
                    + id
                    + "/photos/"
                    + Long.toString(first.get("photoId").longValue()),
                cookie))
        .andExpect(status().isNoContent());
    assertError(
        mockMvc.perform(withSession(complete(id, content), cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(objectStorage.find(stored)).isEmpty();
  }

  @Test
  void 세션_사무소_매물_경계를_넘어_완료하거나_취소할_수_없고_중단하면_객체를_남기지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    var other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    var changed = cookieOf(owner);
    long id = createProperty(cookie, "세션", categoryIdOf("OFFICETEL"));
    long second = createProperty(cookie, "다른 매물", categoryIdOf("OFFICETEL"));
    byte[] content = Arrays.copyOf(PhotoSanitizerTest.minimalPng(), SIZE);
    mockMvc.perform(withSession(part(id, 0, content), cookie)).andExpect(status().isNoContent());
    try {
      for (var denied : java.util.List.of(other, changed)) {
        assertError(
            mockMvc.perform(withSession(request(id, "cancel"), denied)),
            ErrorCode.RESOURCE_NOT_FOUND);
        assertError(
            mockMvc.perform(withSession(complete(id, content), denied)),
            ErrorCode.RESOURCE_NOT_FOUND);
      }
      assertError(
          mockMvc.perform(withSession(part(second, 1, content), cookie)),
          ErrorCode.RESOURCE_NOT_FOUND);
      mockMvc.perform(withSession(part(id, 1, content), cookie)).andExpect(status().isNoContent());
    } finally {
      mockMvc.perform(withSession(request(id, "cancel"), cookie)).andExpect(status().isNoContent());
    }
    assertError(
        mockMvc.perform(withSession(complete(id, content), cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(propertyVersion(id)).isOne();
  }

  @Test
  void 모든_단계에_세션_CSRF와_역할_및_사무소_쓰기_제한을_적용한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    var deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    long id = createProperty(cookie, "접근", categoryIdOf("OFFICETEL"));
    byte[] bytes = new byte[10];
    for (String route : java.util.List.of("parts/0", "complete", "cancel")) {
      var type =
          route.equals("complete")
              ? MediaType.APPLICATION_JSON
              : MediaType.APPLICATION_OCTET_STREAM;
      mockMvc
          .perform(request(id, route).contentType(type).content(bytes).cookie(cookie))
          .andExpect(status().isForbidden());
      assertError(
          mockMvc.perform(withSession(request(id, route).contentType(type), null)),
          ErrorCode.UNAUTHENTICATED);
      assertError(
          mockMvc.perform(withSession(request(id, route).contentType(type), deputy)),
          ErrorCode.FORBIDDEN);
    }
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, ended_at) VALUES (?, 'SOLO', 'ENDED',"
            + " now())",
        owner.office().getId());
    for (String route : java.util.List.of("parts/0", "complete", "cancel")) {
      var type =
          route.equals("complete")
              ? MediaType.APPLICATION_JSON
              : MediaType.APPLICATION_OCTET_STREAM;
      assertError(
          mockMvc.perform(withSession(request(id, route).contentType(type), cookie)),
          ErrorCode.OFFICE_WRITE_RESTRICTED);
    }
  }

  @Test
  void 잘못된_해시와_형식은_버리고_첫_조각부터_다시_받는다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "검증", categoryIdOf("OFFICETEL"));
    byte[] content = new byte[SIZE];
    transfer(id, cookie, content);
    content[15] = 3;
    assertError(
        mockMvc.perform(withSession(complete(id, content), cookie)), ErrorCode.INVALID_REQUEST);
    transfer(id, cookie, content);
    assertError(
        mockMvc.perform(withSession(complete(id, content), cookie)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(withSession(complete(id, content), cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(propertyVersion(id)).isOne();
  }
}
