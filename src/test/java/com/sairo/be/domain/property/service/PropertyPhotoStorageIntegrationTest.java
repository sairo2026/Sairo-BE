package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.entity.PropertyPhoto;
import com.sairo.be.domain.property.repository.PropertyPhotoRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.time.Clock;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PropertyPhotoStorageIntegrationTest extends PropertyIntegrationTestBase {
  @Autowired PropertyRepository properties;
  @Autowired PropertyPhotoRepository photos;
  @Autowired PropertyGuard guard;
  @Autowired PropertyViewAssembler assembler;
  @Autowired Clock clock;
  @Autowired PlatformTransactionManager transactions;
  @Autowired PropertyPhotoService service;

  // 실제 저장 후 응답 직전의 실패나 경합만 주입한다. 조회·URL 발급은 기존 저장소를 사용한다.
  private PropertyPhotoService whenStored(Consumer<String> afterPut) {
    var storage =
        new InMemoryObjectStorage() {
          @Override
          public void put(String key, byte[] content, String contentType) {
            objectStorage.put(key, content, contentType);
            afterPut.accept(key);
          }

          @Override
          public void delete(String key) {
            objectStorage.delete(key);
          }
        };
    return new PropertyPhotoService(
        properties, photos, guard, assembler, storage, clock, transactions);
  }

  private static MockMultipartFile png() {
    return new MockMultipartFile("file", "room.png", "image/png", PhotoSanitizerTest.minimalPng());
  }

  @Test
  void 저장소가_파일을_받고_PUT_응답이_끊기면_객체를_회수한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "응답 유실", categoryIdOf("OFFICETEL"));
    var key = new AtomicReference<String>();
    var interrupted =
        whenStored(
            stored -> {
              key.set(stored);
              throw new IllegalStateException("PUT interrupted");
            });
    assertThatThrownBy(() -> interrupted.upload(owner.principal(), id, png(), null, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("PUT interrupted");
    assertThat(objectStorage.find(key.get())).isEmpty();
    assertThat(photos.countByPropertyId(id)).isZero();
    assertThat(propertyVersion(id)).isEqualTo(1);
  }

  @Test
  void 등록은_외부_롤백에서_객체를_회수하고_삭제는_커밋될_때만_객체를_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "롤백", categoryIdOf("OFFICETEL"));
    var tx = new TransactionTemplate(transactions);
    String key =
        tx.execute(
            status -> {
              var uploaded = service.upload(owner.principal(), id, png(), null, null);
              assertThat(objectStorage.find(uploaded.objectKey())).isPresent();
              status.setRollbackOnly();
              return uploaded.objectKey();
            });
    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(photos.countByPropertyId(id)).isZero();
    assertThat(propertyVersion(id)).isEqualTo(1);
    var kept = service.upload(owner.principal(), id, png(), null, null);
    tx.executeWithoutResult(
        status -> {
          service.delete(owner.principal(), id, kept.photoId());
          status.setRollbackOnly();
        });
    assertThat(objectStorage.find(kept.objectKey())).isPresent();
    assertThat(photos.existsById(kept.photoId())).isTrue();
    assertThat(propertyVersion(id)).isEqualTo(2);
  }

  @Test
  void 전송_중_보관된_매물에는_사진을_등록하지_않고_객체도_회수한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "보관 경합", categoryIdOf("OFFICETEL"));
    var key = new AtomicReference<String>();
    var racing =
        whenStored(
            stored -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              key.set(stored);
              archive(id);
            });
    assertThatThrownBy(() -> racing.upload(owner.principal(), id, png(), null, null))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.PROPERTY_ARCHIVED));
    assertThat(objectStorage.find(key.get())).isEmpty();
    assertThat(photos.countByPropertyId(id)).isZero();
  }

  @Test
  void 마지막_한_자리에_동시에_올려도_한_건만_등록하고_나머지_객체를_정리한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "동시 전송", categoryIdOf("OFFICETEL"));
    photos.saveAllAndFlush(
        IntStream.rangeClosed(1, 19)
            .mapToObj(i -> PropertyPhoto.of(id, "properties/" + id + "/" + i, null, i))
            .toList());
    var bothStored = new CyclicBarrier(2);
    var keys = new ConcurrentLinkedQueue<String>();
    var racing =
        whenStored(
            key -> {
              keys.add(key);
              try {
                bothStored.await(10, TimeUnit.SECONDS);
              } catch (Exception e) {
                throw new AssertionError(e);
              }
            });
    Callable<String> attempt =
        () -> {
          try {
            racing.upload(owner.principal(), id, png(), null, null);
            return "CREATED";
          } catch (BusinessException ex) {
            return ex.getErrorCode().name();
          }
        };
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(attempt);
      var second = pool.submit(attempt);
      assertThat(
              java.util.List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder("CREATED", "INVALID_REQUEST");
    }
    var rows = photos.findByPropertyIdOrderBySortOrderAscIdAsc(id);
    assertThat(rows).hasSize(20);
    String winner = rows.getLast().getObjectKey();
    assertThat(keys).hasSize(2).contains(winner);
    for (String key : keys) {
      assertThat(objectStorage.find(key).isPresent()).isEqualTo(key.equals(winner));
    }
    assertThat(propertyVersion(id)).isEqualTo(2);
  }
}
