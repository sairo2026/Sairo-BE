package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.migration.service.ImportUploadScheduler;
import com.sairo.be.domain.migration.service.ImportUploadSplitter;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PhotoSanitizer;
import com.sairo.be.domain.property.service.PhotoSanitizerTest;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.property-photo-part-upload-enabled=true")
class PropertyPhotoPartUploadIntegrationTest extends PropertyIntegrationTestBase {

  private static final int PART = ImportLargeUploadPolicy.PART_BYTES;
  private static final String BODY = "{\"description\":\"거실\",\"sortOrder\":7}";

  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;

  private TestData.Staff owner;
  private Cookie cookie;
  private long propertyId;
  private String url;

  @BeforeEach
  void prepareProperty() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    propertyId = createProperty(cookie, "이어 올리기", categoryIdOf("OFFICETEL"));
    url = "/api/properties/" + propertyId + "/photo-uploads";
  }

  private static byte[] jpeg(int size) throws Exception {
    return Arrays.copyOf(PhotoSanitizerTest.jpegWithExif(), size);
  }

  private ResultActions start(Cookie as, String fileName, long size, String sha256)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            url,
            "{\"fileName\":\""
                + fileName
                + "\",\"size\":"
                + size
                + ",\"sha256\":\""
                + sha256
                + "\"}",
            as));
  }

  private JsonNode started(byte[] content) throws Exception {
    return AuthFlowSupport.json(
        start(cookie, "IMG_1.JPG", content.length, HmacSupport.sha256Hex(content))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private ResultActions part(Cookie as, long uploadId, int index, byte[] content) throws Exception {
    int from = index * PART;
    return mockMvc.perform(
        withSession(
            put(url + "/" + uploadId + "/parts/" + index)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(Arrays.copyOfRange(content, from, Math.min(content.length, from + PART))),
            as));
  }

  private ResultActions complete(Cookie as, long uploadId) throws Exception {
    return mockMvc.perform(jsonPostAs(url + "/" + uploadId + "/complete", BODY, as));
  }

  private int count(String table) {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class);
  }

  @Test
  void 끊긴_조각부터_이어_보내_한_번만_등록하고_위치_정보와_조각을_남기지_않는다() throws Exception {
    byte[] content = jpeg(PART + 10);
    JsonNode created = started(content);
    long id = created.get("uploadId").longValue();
    assertThat(created.get("partCount").asInt()).isEqualTo(2);
    assertThat(OffsetDateTime.parse(created.get("expiresAt").asString()).toInstant())
        .isBefore(Instant.now().plus(Duration.ofMinutes(61)));
    part(cookie, id, 1, content).andExpect(status().isNoContent());
    part(cookie, id, 1, content).andExpect(status().isNoContent());
    assertError(complete(cookie, id), ErrorCode.INVALID_TRANSITION);

    JsonNode resumed = started(content);
    assertThat(resumed.get("uploadId").longValue()).isEqualTo(id);
    assertThat(resumed.get("receivedParts").toString()).isEqualTo("[1]");
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    JsonNode photo =
        AuthFlowSupport.json(complete(cookie, id).andExpect(status().isCreated()).andReturn());

    assertThat(photo.get("description").asString()).isEqualTo("거실");
    assertThat(photo.get("sortOrder").intValue()).isEqualTo(7);
    assertThat(objectStorage.find(photo.get("objectKey").asString()).orElseThrow())
        .isEqualTo(PhotoSanitizer.sanitize(content).content());
    assertThat(count("import_upload_part")).isZero();
    mockMvc
        .perform(authedGet(url + "/" + id, cookie))
        .andExpect(jsonPath("$.status").value("COMPLETED"));

    JsonNode replay =
        AuthFlowSupport.json(complete(cookie, id).andExpect(status().isCreated()).andReturn());
    assertThat(replay.get("photoId")).isEqualTo(photo.get("photoId"));
    assertThat(count("property_photo")).isOne();
    assertThat(propertyVersion(propertyId)).isEqualTo(2);

    mockMvc
        .perform(
            deleteAs(
                "/api/properties/" + propertyId + "/photos/" + photo.get("photoId").longValue(),
                cookie))
        .andExpect(status().isNoContent());
    assertError(complete(cookie, id), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(count("property_photo")).isZero();
  }

  @Test
  void 다른_직원과_다른_사무소와_권한_없는_직원은_남의_올리기를_쓸_수_없다() throws Exception {
    byte[] content = jpeg(5_000);
    long id = started(content).get("uploadId").longValue();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (Cookie denied : new Cookie[] {agent, other}) {
      assertError(mockMvc.perform(authedGet(url + "/" + id, denied)), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(part(denied, id, 0, content), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(complete(denied, id), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(withSession(delete(url + "/" + id), denied)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertError(start(other, "a.jpg", 10, "a".repeat(64)), ErrorCode.RESOURCE_NOT_FOUND);
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    assertError(start(deputy, "a.jpg", 10, "a".repeat(64)), ErrorCode.FORBIDDEN);
    assertError(complete(deputy, id), ErrorCode.FORBIDDEN);
    assertThat(count("property_photo")).isZero();
  }

  @Test
  void 형식과_크기와_내용이_맞지_않거나_매물이_보관되면_등록하지_않는다() throws Exception {
    byte[] content = jpeg(5_000);
    String hash = HmacSupport.sha256Hex(content);
    assertError(start(cookie, "a.pdf", 10, hash), ErrorCode.INVALID_REQUEST);
    assertError(start(cookie, "a.jpg", 10L * 1024 * 1024 + 1, hash), ErrorCode.INVALID_REQUEST);

    byte[] text = "사진이 아닌 내용".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    long broken = started(text).get("uploadId").longValue();
    part(cookie, broken, 0, text).andExpect(status().isNoContent());
    assertError(complete(cookie, broken), ErrorCode.INVALID_REQUEST);

    long id = started(content).get("uploadId").longValue();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    archive(propertyId);
    assertError(part(cookie, id, 0, content), ErrorCode.PROPERTY_ARCHIVED);
    assertError(complete(cookie, id), ErrorCode.PROPERTY_ARCHIVED);
    assertThat(count("property_photo")).isZero();
  }

  @Test
  void 한_시간_동안_이어지지_않은_사진_조각만_먼저_지운다() throws Exception {
    byte[] content = jpeg(5_000);
    long id = started(content).get("uploadId").longValue();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    String key =
        jdbcTemplate.queryForObject("SELECT object_key FROM import_upload_part", String.class);
    jdbcTemplate.update(
        "INSERT INTO import_upload (kind, subject_id, user_id, file_name, file_size, file_sha256,"
            + " part_bytes, part_count, created_at, updated_at) VALUES ('REGISTRATION_EVIDENCE', 1,"
            + " ?, 'file.pdf', 10, ?, 10, 1, now(), now())",
        owner.principal().userId(),
        "a".repeat(64));
    var scheduler = new ImportUploadScheduler(uploads, splitter, Clock.systemUTC());
    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '50 minutes'");
    scheduler.purge();
    assertThat(objectStorage.find(key)).isPresent();

    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '61 minutes'");
    scheduler.purge();

    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(count("import_upload_part")).isZero();
    assertError(complete(cookie, id), ErrorCode.INVALID_TRANSITION);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM import_upload WHERE kind = 'REGISTRATION_EVIDENCE'",
                String.class))
        .isEqualTo("UPLOADING");
  }
}
