package com.sairo.be.domain.property.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PhotoSanitizerTest;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@IntegrationTest
@TestPropertySource(
    properties = {
      "spring.datasource.hikari.maximum-pool-size=" + UploadCleanupConnectionIntegrationTest.POOL,
      "spring.datasource.hikari.minimum-idle=" + UploadCleanupConnectionIntegrationTest.POOL,
      "spring.datasource.hikari.connection-timeout=5000",
      "sairo.property-photo-part-upload-enabled=true"
    })
class UploadCleanupConnectionIntegrationTest extends PropertyIntegrationTestBase {

  static final int POOL = 3;
  private static final int EACH = 4;
  private static final int RETRIES = 5;

  @MockitoSpyBean private InMemoryObjectStorage storage;

  private final List<Boolean> deletedInTransaction =
      Collections.synchronizedList(new ArrayList<>());

  private long startUpload(String url, String fileName, String type, byte[] content, Cookie cookie)
      throws Exception {
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            url,
                            "{\"fileName\":\""
                                + fileName
                                + "\",\"size\":"
                                + content.length
                                + ",\"sha256\":\""
                                + HmacSupport.sha256Hex(content)
                                + "\""
                                + type
                                + "}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("uploadId")
            .longValue();
    assertThat(content.length).isLessThanOrEqualTo(ImportLargeUploadPolicy.PART_BYTES);
    mockMvc
        .perform(
            withSession(
                put(url + "/" + id + "/parts/0")
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .content(content),
                cookie))
        .andExpect(status().isNoContent());
    return id;
  }

  private long upload(String url, Cookie cookie) throws Exception {
    return startUpload(url, "a.jpg", "", PhotoSanitizerTest.jpegWithExif(), cookie);
  }

  private long photo(long propertyId, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    photoUpload(
                        "/api/properties/" + propertyId + "/photos",
                        cookie,
                        PhotoSanitizerTest.minimalPng(),
                        "image/png",
                        null))
                .andExpect(status().isCreated())
                .andReturn())
        .get("photoId")
        .longValue();
  }

  @Test
  void 연결_수보다_많은_취소와_완료와_삭제가_동시에_와도_모두_끝나고_정리는_연결을_돌려준_뒤에_한다() throws Exception {
    List<RequestBuilder> requests = new ArrayList<>();
    for (int i = 0; i < EACH; i++) {
      Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
      long property = createProperty(cookie, "동시 정리", categoryIdOf("OFFICETEL"));
      String photos = "/api/properties/" + property + "/photos";
      String uploads = "/api/properties/" + property + "/photo-uploads";
      long draft = createProperty(cookie, "임시저장 삭제", categoryIdOf("OFFICETEL"));
      photo(draft, cookie);
      long cancelled = upload(uploads, cookie);
      requests.add(deleteAs(uploads + "/" + cancelled, cookie));
      Cookie another = cookieOf(newStaff(OfficeMembershipRole.OWNER));
      long completing = createProperty(another, "동시 완료", categoryIdOf("OFFICETEL"));
      String completions = "/api/properties/" + completing + "/photo-uploads";
      requests.add(
          jsonPostAs(
              completions + "/" + upload(completions, another) + "/complete", "{}", another));
      byte[] csv = "고객번호,이름\n1,가람\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      long imported =
          startUpload("/api/import-uploads", "a.csv", ",\"targetType\":\"CUSTOMER\"", csv, cookie);
      requests.add(deleteAs("/api/import-uploads/" + imported, cookie));
      requests.add(deleteAs(photos + "/" + photo(property, cookie), cookie));
      requests.add(deleteAs("/api/properties/" + draft, cookie));
    }
    doAnswer(
            call -> {
              deletedInTransaction.add(
                  TransactionSynchronizationManager.isActualTransactionActive());
              return call.callRealMethod();
            })
        .when(storage)
        .delete(anyString());

    List<Integer> statuses = runTogether(requests);

    assertThat(statuses).hasSize(EACH * 5).allSatisfy(s -> assertThat(s).isBetween(200, 204));
    assertThat(deletedInTransaction).hasSize(EACH * 5).containsOnly(false);
    assertThat(count("import_upload_part")).isZero();
    assertThat(count("deletion_pending_object WHERE target_type = 'PROPERTY_PHOTO'")).isZero();
    assertThat(count("property_photo")).isEqualTo(EACH);
  }

  private int count(String from) {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM " + from, Integer.class);
  }

  private int settled(RequestBuilder request) throws Exception {
    for (int attempt = 0; ; attempt++) {
      var response = mockMvc.perform(request).andReturn().getResponse();
      if (response.getStatus() != 429 || attempt == RETRIES) {
        return response.getStatus();
      }
      String wait = response.getHeader("Retry-After");
      assertThat(wait).isEqualTo("2");
      Thread.sleep(Duration.ofSeconds(Long.parseLong(wait)));
    }
  }

  private List<Integer> runTogether(List<RequestBuilder> requests) throws Exception {
    CyclicBarrier start = new CyclicBarrier(requests.size());
    try (var pool = Executors.newFixedThreadPool(requests.size())) {
      List<Future<Integer>> futures = new ArrayList<>();
      for (RequestBuilder request : requests) {
        futures.add(
            pool.submit(
                () -> {
                  start.await(10, TimeUnit.SECONDS);
                  return settled(request);
                }));
      }
      List<Integer> statuses = new ArrayList<>();
      for (Future<Integer> future : futures) {
        statuses.add(future.get(30, TimeUnit.SECONDS));
      }
      return statuses;
    }
  }
}
