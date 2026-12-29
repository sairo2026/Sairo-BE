package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.repository.PropertyPhotoThumbnailRepository;
import com.sairo.be.domain.property.service.PhotoOrientationTest;
import com.sairo.be.domain.property.service.PhotoSanitizerTest;
import com.sairo.be.domain.property.service.PhotoThumbnailerTest;
import com.sairo.be.domain.property.service.PropertyPhotoService;
import com.sairo.be.domain.property.service.PropertyPhotoThumbnailService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class PropertyPhotoThumbnailIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private PropertyPhotoThumbnailRepository thumbnailRepository;
  @Autowired private PropertyPhotoService photoService;
  @Autowired private Clock clock;

  private long upload(Cookie cookie, long propertyId, byte[] content, String type)
      throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    photoUpload(
                        "/api/properties/" + propertyId + "/photos", cookie, content, type, null))
                .andExpect(status().isCreated())
                .andReturn())
        .get("photoId")
        .longValue();
  }

  private static byte[] room() throws Exception {
    return PhotoThumbnailerTest.image(1600, 1200, BufferedImage.TYPE_INT_RGB, "jpg");
  }

  private JsonNode cover(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/properties/slice", "{\"criteria\":{}}", cookie))
                .andExpect(status().isOk())
                .andReturn())
        .get("items")
        .get(0)
        .path("coverPhoto");
  }

  private String thumbnailKey(long photoId) {
    return jdbcTemplate.queryForObject(
        "SELECT thumbnail_object_key FROM property_photo WHERE id = ?", String.class, photoId);
  }

  @Test
  void 목록은_첫_사진의_작은_그림_경로를_주고_순서를_바꾸거나_지우면_대표가_바뀐다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "대표 사진", categoryIdOf("OFFICETEL"));
    assertThat(cover(cookie).isNull() || cover(cookie).isMissingNode()).isTrue();
    long first = upload(cookie, id, room(), "image/jpeg");
    long second = upload(cookie, id, room(), "image/jpeg");
    assertThat(cover(cookie).get("photoId").longValue()).isEqualTo(first);
    String url = cover(cookie).get("thumbnailUrl").asString();
    assertThat(url).isEqualTo("/api/properties/" + id + "/photos/" + first + "/thumbnail");

    var response =
        mockMvc
            .perform(authedGet(url, cookie))
            .andExpect(status().isOk())
            .andExpect(content().contentType("image/jpeg"))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-cache"))
            .andReturn()
            .getResponse();
    var image = ImageIO.read(new ByteArrayInputStream(response.getContentAsByteArray()));
    assertThat(image.getWidth()).isEqualTo(320);
    assertThat(image.getHeight()).isEqualTo(240);
    String etag = response.getHeader(HttpHeaders.ETAG);
    mockMvc
        .perform(authedGet(url, cookie).header(HttpHeaders.IF_NONE_MATCH, etag))
        .andExpect(status().isNotModified())
        .andExpect(header().string(HttpHeaders.ETAG, etag))
        .andExpect(content().bytes(new byte[0]));

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/properties/" + id + "/photos/" + second,
                "{\"sortOrder\":0}",
                cookie,
                propertyVersion(id)))
        .andExpect(status().isOk());
    assertThat(cover(cookie).get("photoId").longValue()).isEqualTo(second);
    assertThat(thumbnailKey(first)).isNotNull();
    mockMvc
        .perform(deleteAs("/api/properties/" + id + "/photos/" + second, cookie))
        .andExpect(status().isNoContent());
    assertThat(cover(cookie).get("photoId").longValue()).isEqualTo(first);
  }

  @Test
  void 작은_그림은_한_번만_만들고_객체가_없어지면_다시_만들며_사진이나_임시저장을_지우면_함께_지운다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "정리", categoryIdOf("OFFICETEL"));
    long photo = upload(cookie, id, room(), "image/jpeg");
    long kept = upload(cookie, id, room(), "image/jpeg");
    String url = "/api/properties/" + id + "/photos/" + photo + "/thumbnail";
    String version = String.valueOf(propertyVersion(id));
    List<Callable<Integer>> calls =
        IntStream.range(0, 4)
            .<Callable<Integer>>mapToObj(
                i ->
                    () ->
                        mockMvc
                            .perform(authedGet(url, cookie))
                            .andReturn()
                            .getResponse()
                            .getStatus())
            .toList();
    try (var pool = Executors.newFixedThreadPool(4)) {
      for (var result : pool.invokeAll(calls)) {
        assertThat(result.get()).isEqualTo(200);
      }
    }
    String key = thumbnailKey(photo);
    assertThat(objectStorage.find(key)).isPresent();
    assertThat(String.valueOf(propertyVersion(id))).isEqualTo(version);
    objectStorage.delete(key);
    mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk());
    assertThat(thumbnailKey(photo)).isEqualTo(key);
    assertThat(objectStorage.find(key)).isPresent();

    mockMvc
        .perform(authedGet("/api/properties/" + id + "/photos/" + kept + "/thumbnail", cookie))
        .andExpect(status().isOk());
    String keptKey = thumbnailKey(kept);
    mockMvc
        .perform(deleteAs("/api/properties/" + id + "/photos/" + photo, cookie))
        .andExpect(status().isNoContent());
    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(objectStorage.find(keptKey)).isPresent();
    mockMvc.perform(deleteAs("/api/properties/" + id, cookie)).andExpect(status().isNoContent());
    assertThat(objectStorage.find(keptKey)).isEmpty();
  }

  @Test
  void 만들_수_없는_사진은_404이고_목록은_경로를_비우며_작은_WebP는_그대로_준다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "형식", categoryIdOf("OFFICETEL"));
    long broken = upload(cookie, id, PhotoSanitizerTest.minimalPng(), "image/png");
    long webp = upload(cookie, id, PhotoSanitizerTest.webpWithExif(), "image/webp");
    String url = cover(cookie).get("thumbnailUrl").asString();
    assertError(mockMvc.perform(authedGet(url, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(cover(cookie).get("photoId").longValue()).isEqualTo(broken);
    assertThat(
            cover(cookie).path("thumbnailUrl").isNull()
                || cover(cookie).path("thumbnailUrl").isMissingNode())
        .isTrue();
    assertError(mockMvc.perform(authedGet(url, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(authedGet("/api/properties/" + id + "/photos/" + webp + "/thumbnail", cookie))
        .andExpect(status().isOk())
        .andExpect(content().contentType("image/webp"));
  }

  @Test
  void 눕혀_찍은_사진은_방향만_남겨_저장하고_작은_그림은_바로_세우며_저장된_사진은_바꾸지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "방향", categoryIdOf("OFFICETEL"));
    byte[] camera = PhotoOrientationTest.jpeg(800, 400, 6);
    long photo = upload(cookie, id, camera, "image/jpeg");
    String key =
        jdbcTemplate.queryForObject(
            "SELECT object_key FROM property_photo WHERE id = ?", String.class, photo);
    byte[] stored = objectStorage.find(key).orElseThrow();
    assertThat(new String(stored, StandardCharsets.ISO_8859_1))
        .contains("Exif")
        .doesNotContain("SECRET");
    byte[] small =
        mockMvc
            .perform(authedGet("/api/properties/" + id + "/photos/" + photo + "/thumbnail", cookie))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    var image = ImageIO.read(new ByteArrayInputStream(small));
    assertThat(image.getWidth()).isEqualTo(160);
    assertThat(image.getHeight()).isEqualTo(320);
    assertThat(objectStorage.find(key).orElseThrow()).isEqualTo(stored);
    for (String[] request :
        new String[][] {
          {"/api/properties/slice", "{\"criteria\":{}}"},
          {"/api/field-search", "{\"query\":\"방향\"}"}
        }) {
      mockMvc
          .perform(jsonPostAs(request[0], request[1], cookie))
          .andExpect(status().isOk())
          .andExpect(content().string(containsString("/photos/" + photo + "/thumbnail")))
          .andExpect(content().string(not(containsString(key))))
          .andExpect(content().string(not(containsString(thumbnailKey(photo)))))
          .andExpect(content().string(not(containsString("objectKey"))));
    }
  }

  @Test
  void 권한이_없어지거나_다른_매물의_사진이면_ETag가_맞아도_막는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createProperty(cookie, "권한", categoryIdOf("OFFICETEL"));
    long other = createProperty(cookie, "다른 매물", categoryIdOf("OFFICETEL"));
    long photo = upload(cookie, id, room(), "image/jpeg");
    String url = "/api/properties/" + id + "/photos/" + photo + "/thumbnail";
    String etag =
        mockMvc
            .perform(authedGet(url, cookie))
            .andReturn()
            .getResponse()
            .getHeader(HttpHeaders.ETAG);
    assertError(
        mockMvc.perform(
            authedGet("/api/properties/" + other + "/photos/" + photo + "/thumbnail", cookie)
                .header(HttpHeaders.IF_NONE_MATCH, etag)),
        ErrorCode.RESOURCE_NOT_FOUND);
    Cookie foreign = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    assertError(
        mockMvc.perform(authedGet(url, foreign).header(HttpHeaders.IF_NONE_MATCH, etag)),
        ErrorCode.RESOURCE_NOT_FOUND);
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    assertError(
        mockMvc.perform(authedGet(url, deputy).header(HttpHeaders.IF_NONE_MATCH, etag)),
        ErrorCode.FORBIDDEN);
  }

  private final class WatchedStorage extends InMemoryObjectStorage {
    private final List<String> stored = new CopyOnWriteArrayList<>();
    private final AtomicInteger unlimitedReads = new AtomicInteger();
    private final AtomicInteger reading = new AtomicInteger();
    private final AtomicInteger mostReading = new AtomicInteger();
    private Consumer<String> whileReading = key -> {};

    @Override
    public void put(String key, byte[] content, String contentType) {
      stored.add(key);
      objectStorage.put(key, content, contentType);
    }

    @Override
    public Optional<byte[]> find(String key) {
      unlimitedReads.incrementAndGet();
      return read(key);
    }

    public Optional<byte[]> findUpTo(String key, long maxBytes) {
      return read(key).filter(content -> content.length <= maxBytes);
    }

    @Override
    public void delete(String key) {
      objectStorage.delete(key);
    }

    private Optional<byte[]> read(String key) {
      mostReading.accumulateAndGet(reading.incrementAndGet(), Math::max);
      try {
        whileReading.accept(key);
        Thread.sleep(100);
        return objectStorage.find(key);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      } finally {
        reading.decrementAndGet();
      }
    }
  }

  private PropertyPhotoThumbnailService freshService(WatchedStorage storage) {
    return new PropertyPhotoThumbnailService(thumbnailRepository, storage, clock);
  }

  private boolean photoExists(long photoId) {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "SELECT EXISTS (SELECT FROM property_photo WHERE id = ?)", Boolean.class, photoId));
  }

  private String photoKey(long photoId) {
    return jdbcTemplate.queryForObject(
        "SELECT object_key FROM property_photo WHERE id = ?", String.class, photoId);
  }

  @Test
  void 작은_그림을_다시_만드는_사이_사진이_지워져도_저장소에_아무것도_남지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "경합", categoryIdOf("OFFICETEL"));
    long photo = upload(cookieOf(owner), id, room(), "image/jpeg");
    String original = photoKey(photo);
    var storage = new WatchedStorage();
    assertThat(freshService(storage).read(owner.principal(), id, photo, null)).isPresent();
    storage.stored.forEach(objectStorage::delete);
    byte[] content = room();
    storage.whileReading =
        key -> {
          if (key.equals(original) && photoExists(photo)) {
            photoService.delete(owner.principal(), id, photo);
            objectStorage.put(original, content, "image/jpeg");
          }
        };
    freshService(storage).read(owner.principal(), id, photo, null);
    assertThat(storage.stored).allSatisfy(key -> assertThat(objectStorage.find(key)).isEmpty());
    assertThat(storage.stored).isEmpty();
  }

  @Test
  void 이전_버전이_사진_행과_원본만_지워도_남는_파일이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "교체 중", categoryIdOf("OFFICETEL"));
    long photo = upload(cookieOf(owner), id, room(), "image/jpeg");
    var storage = new WatchedStorage();
    assertThat(freshService(storage).read(owner.principal(), id, photo, null)).isPresent();
    objectStorage.delete(photoKey(photo));
    jdbcTemplate.update("DELETE FROM property_photo WHERE id = ?", photo);
    assertThat(storage.stored).allSatisfy(key -> assertThat(objectStorage.find(key)).isEmpty());
  }

  @Test
  void 원본은_크기를_제한해_읽고_WebP를_한꺼번에_불러도_한_장씩만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createProperty(cookie, "동시", categoryIdOf("OFFICETEL"));
    List<Long> photos = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      photos.add(upload(cookie, id, PhotoSanitizerTest.webpWithExif(), "image/webp"));
    }
    var storage = new WatchedStorage();
    var service = freshService(storage);
    List<Callable<Boolean>> calls =
        photos.stream()
            .<Callable<Boolean>>map(
                photo -> () -> service.read(owner.principal(), id, photo, null).isPresent())
            .toList();
    try (var pool = Executors.newFixedThreadPool(4)) {
      for (var result : pool.invokeAll(calls)) {
        assertThat(result.get()).isTrue();
      }
    }
    assertThat(storage.mostReading.get()).isEqualTo(1);
    assertThat(storage.unlimitedReads.get()).isZero();
  }
}
