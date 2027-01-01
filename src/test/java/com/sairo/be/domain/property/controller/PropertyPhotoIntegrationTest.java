package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.ImportUploadScheduler;
import com.sairo.be.domain.migration.service.ImportUploadSplitter;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PhotoSanitizerTest;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

@IntegrationTest
class PropertyPhotoIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;

  private String photos(long propertyId) {
    return "/api/properties/" + propertyId + "/photos";
  }

  private long upload(Cookie cookie, long propertyId, byte[] content, String type)
      throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(photoUpload(photos(propertyId), cookie, content, type, null))
                .andExpect(status().isCreated())
                .andReturn())
        .get("photoId")
        .longValue();
  }

  @Test
  void JPG를_올리면_EXIF를_제거해_저장하고_서명_URL과_올라간_버전을_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createProperty(cookie, "사진", categoryIdOf("OFFICETEL"));
    mockMvc
        .perform(
            photoUpload(photos(id), cookie, PhotoSanitizerTest.jpegWithExif(), "image/jpeg", "거실"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.description").value("거실"))
        .andExpect(jsonPath("$.sortOrder").value(1))
        .andExpect(jsonPath("$.url").isString())
        .andExpect(jsonPath("$.urlExpiresAt").isString())
        .andExpect(jsonPath("$.officeId").value(owner.office().getId()))
        .andExpect(jsonPath("$.version").value(2))
        .andExpect(
            jsonPath("$.objectKey")
                .value(org.hamcrest.Matchers.startsWith("properties/" + id + "/")));
    String key =
        jdbcTemplate.queryForObject(
            "SELECT object_key FROM property_photo WHERE property_id = ?", String.class, id);
    byte[] stored = objectStorage.find(key).orElseThrow();
    assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("GPSLatitude");
    assertThat(key).endsWith(".jpg");
  }

  @Test
  void PNG와_WebP도_올릴_수_있고_정렬_순서를_따로_받는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "형식", categoryIdOf("OFFICETEL"));
    upload(cookie, id, PhotoSanitizerTest.pngWithMetadata(), "image/png");
    upload(cookie, id, PhotoSanitizerTest.webpWithExif(), "image/webp");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT object_key FROM property_photo WHERE property_id = ? ORDER BY id",
                String.class,
                id))
        .hasSize(2)
        .satisfies(
            keys -> {
              assertThat(keys.get(0)).endsWith(".png");
              assertThat(keys.get(1)).endsWith(".webp");
            });
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT sort_order FROM property_photo WHERE property_id = ? ORDER BY id",
                Integer.class,
                id))
        .containsExactly(1, 2);
  }

  @Test
  void 지원하지_않는_형식_빈_파일_큰_파일은_400이다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "검증", categoryIdOf("OFFICETEL"));
    assertFieldError(
        mockMvc.perform(
            photoUpload(
                photos(id),
                cookie,
                "GIF89a....".getBytes(StandardCharsets.US_ASCII),
                "image/gif",
                null)),
        "file",
        "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(photoUpload(photos(id), cookie, new byte[0], "image/png", null)),
        "file",
        "REQUIRED");
    byte[] huge = new byte[10 * 1024 * 1024 + 1];
    byte[] png = PhotoSanitizerTest.minimalPng();
    System.arraycopy(png, 0, huge, 0, png.length);
    assertFieldError(
        mockMvc.perform(photoUpload(photos(id), cookie, huge, "image/png", null)),
        "file",
        "TOO_LONG");
    assertError(
        mockMvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart(
                    photos(id))
                .cookie(cookie)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)),
        ErrorCode.INVALID_REQUEST);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property_photo WHERE property_id = ?", Long.class, id))
        .isZero();
  }

  @Test
  void 정확히_10MiB인_파일은_허용하고_종료_청크_이후는_저장하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "파일 크기", categoryIdOf("OFFICETEL"));
    byte[] png = PhotoSanitizerTest.minimalPng();
    long photo = upload(cookie, id, java.util.Arrays.copyOf(png, 10 * 1024 * 1024), "image/png");
    String key =
        jdbcTemplate.queryForObject(
            "SELECT object_key FROM property_photo WHERE id = ?", String.class, photo);
    assertThat(objectStorage.find(key).orElseThrow()).isEqualTo(png);
  }

  @Test
  void 스물한_번째_사진은_400이다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "스무장", categoryIdOf("OFFICETEL"));
    byte[] png = PhotoSanitizerTest.minimalPng();
    for (int i = 0; i < 20; i++) {
      upload(cookie, id, png, "image/png");
    }
    assertFieldError(
        mockMvc.perform(photoUpload(photos(id), cookie, png, "image/png", null)),
        "file",
        "OUT_OF_RANGE");
  }

  @Test
  void 보관된_매물과_다른_사무소_매물에는_올릴_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "격리", categoryIdOf("OFFICETEL"));
    byte[] png = PhotoSanitizerTest.minimalPng();
    assertError(
        mockMvc.perform(photoUpload(photos(id), cookieOf(other), png, "image/png", null)),
        ErrorCode.RESOURCE_NOT_FOUND);
    archive(id);
    assertError(
        mockMvc.perform(photoUpload(photos(id), cookieOf(owner), png, "image/png", null)),
        ErrorCode.PROPERTY_ARCHIVED);
  }

  @Test
  void 설명과_정렬_순서를_보낸_필드만_바꾸고_매물_버전을_올린다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "수정", categoryIdOf("OFFICETEL"));
    long photoId = upload(cookie, id, PhotoSanitizerTest.minimalPng(), "image/png");
    String url = photos(id) + "/" + photoId;
    mockMvc
        .perform(jsonPatchAs(url, "{\"description\":\"침실\",\"sortOrder\":5}", cookie, 2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.description").value("침실"))
        .andExpect(jsonPath("$.sortOrder").value(5))
        .andExpect(jsonPath("$.url").isString())
        .andExpect(jsonPath("$.version").value(3));
    mockMvc
        .perform(jsonPatchAs(url, "{\"description\":null}", cookie, 3))
        .andExpect(jsonPath("$.description").doesNotExist())
        .andExpect(jsonPath("$.sortOrder").value(5))
        .andExpect(jsonPath("$.version").value(4));
  }

  @Test
  void 사진_수정의_잘못된_요청은_각각_정해진_오류를_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createProperty(cookie, "오류", categoryIdOf("OFFICETEL"));
    long photoId = upload(cookie, id, PhotoSanitizerTest.minimalPng(), "image/png");
    String url = photos(id) + "/" + photoId;
    assertError(mockMvc.perform(jsonPatchAs(url, "{}", cookie, 2)), ErrorCode.INVALID_REQUEST);
    assertFieldError(
        mockMvc.perform(jsonPatchAs(url, "{\"sortOrder\":\"1\"}", cookie, 2)),
        "sortOrder",
        "TYPE_MISMATCH");
    assertFieldError(
        mockMvc.perform(jsonPatchAs(url, "{\"objectKey\":\"x\"}", cookie, 2)),
        "objectKey",
        "NOT_ALLOWED");
    assertError(
        mockMvc.perform(jsonPatchAs(url, "{\"sortOrder\":1}", cookie, null)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(jsonPatchAs(url, "{\"sortOrder\":1}", cookie, 1)),
        ErrorCode.VERSION_CONFLICT);
    assertError(
        mockMvc.perform(jsonPatchAs(photos(id) + "/99999", "{\"sortOrder\":1}", cookie, 2)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPatchAs(url, "{\"sortOrder\":1}", cookieOf(other), 2)),
        ErrorCode.RESOURCE_NOT_FOUND);
    archive(id);
    assertError(
        mockMvc.perform(jsonPatchAs(url, "{\"sortOrder\":1}", cookie, 2)),
        ErrorCode.PROPERTY_ARCHIVED);
  }

  private String coverUrl(long propertyId) {
    return "/api/properties/" + propertyId + "/cover-photo";
  }

  private static String cover(long photoId) {
    return "{\"photoId\":" + photoId + "}";
  }

  private List<Long> order(long propertyId) {
    return jdbcTemplate.queryForList(
        "SELECT id FROM property_photo WHERE property_id = ? ORDER BY sort_order, id",
        Long.class,
        propertyId);
  }

  @Test
  void 대표로_지정하면_나머지_순서를_지키며_맨_앞으로_옮기고_다시_보내도_그대로다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "대표", categoryIdOf("OFFICETEL"));
    byte[] png = PhotoSanitizerTest.minimalPng();
    long first = upload(cookie, id, png, "image/png");
    long second = upload(cookie, id, png, "image/png");
    long third = upload(cookie, id, png, "image/png");
    jdbcTemplate.update(
        "UPDATE property_photo SET sort_order = ? WHERE property_id = ?", Integer.MIN_VALUE, id);
    long version = propertyVersion(id);
    String changed =
        mockMvc
            .perform(jsonPutAs(coverUrl(id), cover(third), cookie, version))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.propertyId").value(id))
            .andExpect(jsonPath("$.photos[0].photoId").value(third))
            .andExpect(jsonPath("$.photos[0].sortOrder").value(1))
            .andExpect(jsonPath("$.photos[1].photoId").value(first))
            .andExpect(jsonPath("$.photos[2].photoId").value(second))
            .andExpect(jsonPath("$.photos[2].sortOrder").value(3))
            .andExpect(jsonPath("$.version").value(version + 1))
            .andReturn()
            .getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    assertThat(changed).doesNotContain("objectKey").doesNotContain("properties/");
    assertThat(order(id)).containsExactly(third, first, second);
    mockMvc
        .perform(authedGet("/api/properties", cookie))
        .andExpect(jsonPath("$.items[0].coverPhoto.photoId").value(third));

    mockMvc
        .perform(jsonPutAs(coverUrl(id), cover(third), cookie, version))
        .andExpect(status().isOk())
        .andExpect(content().json(changed));
    assertThat(propertyVersion(id)).isEqualTo(version + 1);
  }

  @Test
  void 대표_지정의_잘못된_요청은_순서를_바꾸지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "대표 오류", categoryIdOf("OFFICETEL"));
    long elsewhere = createProperty(cookie, "다른 매물", categoryIdOf("OFFICETEL"));
    byte[] png = PhotoSanitizerTest.minimalPng();
    long first = upload(cookie, id, png, "image/png");
    long second = upload(cookie, id, png, "image/png");
    long foreign = upload(cookie, elsewhere, png, "image/png");
    long version = propertyVersion(id);
    String url = coverUrl(id);
    assertFieldError(mockMvc.perform(jsonPutAs(url, "{}", cookie, version)), "photoId", "REQUIRED");
    assertError(
        mockMvc.perform(jsonPutAs(url, cover(second), cookie, null)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(jsonPutAs(url, cover(second), cookie, version - 1)),
        ErrorCode.VERSION_CONFLICT);
    assertError(
        mockMvc.perform(jsonPutAs(url, cover(foreign), cookie, version)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPutAs(url, cover(second), other, version)),
        ErrorCode.RESOURCE_NOT_FOUND);
    archive(id);
    assertError(
        mockMvc.perform(jsonPutAs(url, cover(second), cookie, version)),
        ErrorCode.PROPERTY_ARCHIVED);
    assertThat(order(id)).containsExactly(first, second);
    assertThat(propertyVersion(id)).isEqualTo(version);
  }

  private List<Integer> atOnce(List<Callable<Integer>> requests) throws Exception {
    List<Integer> statuses = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(requests.size())) {
      for (var result : pool.invokeAll(requests)) {
        statuses.add(result.get());
      }
    }
    return statuses;
  }

  private int coverStatus(Cookie cookie, long propertyId, long photoId, long version)
      throws Exception {
    return mockMvc
        .perform(jsonPutAs(coverUrl(propertyId), cover(photoId), cookie, version))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  @Test
  void 동시에_대표를_바꾸면_하나만_반영되고_같은_요청이면_한_번만_바뀐다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] png = PhotoSanitizerTest.minimalPng();
    for (int round = 0; round < 5; round++) {
      long id = createProperty(cookie, "동시 " + round, categoryIdOf("OFFICETEL"));
      long first = upload(cookie, id, png, "image/png");
      long second = upload(cookie, id, png, "image/png");
      long third = upload(cookie, id, png, "image/png");
      long version = propertyVersion(id);
      assertThat(
              atOnce(
                  List.of(
                      () -> coverStatus(cookie, id, second, version),
                      () -> coverStatus(cookie, id, third, version))))
          .containsExactlyInAnyOrder(200, 409);
      assertThat(propertyVersion(id)).isEqualTo(version + 1);
      assertThat(order(id)).isIn(List.of(second, first, third), List.of(third, first, second));

      long last = order(id).getLast();
      assertThat(
              atOnce(
                  List.of(
                      () -> coverStatus(cookie, id, last, version + 1),
                      () -> coverStatus(cookie, id, last, version + 1))))
          .containsExactly(200, 200);
      assertThat(propertyVersion(id)).isEqualTo(version + 2);
      assertThat(order(id).getFirst()).isEqualTo(last);
    }
  }

  @Test
  void 대표로_지정하는_사진을_동시에_지워도_남은_사진의_순서가_맞다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] png = PhotoSanitizerTest.minimalPng();
    for (int round = 0; round < 5; round++) {
      long id = createProperty(cookie, "삭제 동시 " + round, categoryIdOf("OFFICETEL"));
      long first = upload(cookie, id, png, "image/png");
      long second = upload(cookie, id, png, "image/png");
      long third = upload(cookie, id, png, "image/png");
      long version = propertyVersion(id);
      var statuses =
          atOnce(
              List.of(
                  () -> coverStatus(cookie, id, third, version),
                  () ->
                      mockMvc
                          .perform(deleteAs(photos(id) + "/" + third, cookie))
                          .andReturn()
                          .getResponse()
                          .getStatus()));
      assertThat(statuses.get(0)).isIn(200, 404);
      assertThat(statuses.get(1)).isEqualTo(204);
      assertThat(order(id)).containsExactly(first, second);
    }
  }

  @Test
  void 삭제하면_행과_저장소_객체가_사라지고_버전이_오른다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createProperty(cookie, "삭제", categoryIdOf("OFFICETEL"));
    long photoId = upload(cookie, id, PhotoSanitizerTest.minimalPng(), "image/png");
    String key =
        jdbcTemplate.queryForObject(
            "SELECT object_key FROM property_photo WHERE id = ?", String.class, photoId);
    assertError(
        mockMvc.perform(deleteAs(photos(id) + "/" + photoId, cookieOf(other))),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc.perform(deleteAs(photos(id) + "/" + photoId, cookie)).andExpect(status().isNoContent());
    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(propertyVersion(id)).isEqualTo(3);
    assertError(
        mockMvc.perform(deleteAs(photos(id) + "/" + photoId, cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    long second = upload(cookie, id, PhotoSanitizerTest.minimalPng(), "image/png");
    archive(id);
    assertError(
        mockMvc.perform(deleteAs(photos(id) + "/" + second, cookie)), ErrorCode.PROPERTY_ARCHIVED);
  }

  @Test
  void 사진_나눠_올리기는_켜기_전에는_시작할_수_없다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "꺼진 기능", categoryIdOf("OFFICETEL"));
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/properties/" + id + "/photo-uploads",
                "{\"fileName\":\"a.jpg\",\"size\":10,\"sha256\":\"" + "a".repeat(64) + "\"}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_upload", Integer.class))
        .isZero();
  }

  @Test
  void 사진_나눠_올리기를_끄면_조회와_취소까지_없는_주소가_되고_남은_조각은_정리_작업이_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long id = createProperty(cookie, "도중에 끈 기능", categoryIdOf("OFFICETEL"));
    long uploadId =
        jdbcTemplate.queryForObject(
            "INSERT INTO import_upload (kind, subject_id, user_id, office_id, membership_id,"
                + " file_name, file_size, file_sha256, part_bytes, part_count, created_at,"
                + " updated_at) VALUES ('PROPERTY_PHOTO', ?, ?, ?, ?, 'file.jpg', 1, ?, 1, 1,"
                + " now(), now()) RETURNING id",
            Long.class,
            id,
            owner.principal().userId(),
            owner.principal().officeId(),
            owner.principal().membershipId(),
            "a".repeat(64));
    objectStorage.put("properties/part", new byte[] {1}, "application/octet-stream");
    jdbcTemplate.update(
        "INSERT INTO import_upload_part (upload_id, part_no, object_key, part_sha256, created_at)"
            + " VALUES (?, 0, 'properties/part', ?, now())",
        uploadId,
        "a".repeat(64));
    archive(id);
    String url = "/api/properties/" + id + "/photo-uploads";

    assertError(
        mockMvc.perform(
            jsonPostAs(
                url,
                "{\"fileName\":\"a.jpg\",\"size\":10,\"sha256\":\"" + "a".repeat(64) + "\"}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            withSession(
                put(url + "/" + uploadId + "/parts/0")
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .content(new byte[] {1}),
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    for (long requested : new long[] {uploadId, Long.MAX_VALUE}) {
      String one = url + "/" + requested;
      for (var request :
          List.of(
              jsonPostAs(one + "/complete", "{}", cookie),
              authedGet(one, cookie),
              deleteAs(one, cookie))) {
        assertError(mockMvc.perform(request), ErrorCode.RESOURCE_NOT_FOUND);
      }
    }
    assertThat(objectStorage.find("properties/part")).isPresent();

    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '61 minutes'");
    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();
    assertThat(objectStorage.find("properties/part")).isEmpty();
  }
}
