package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.entity.PropertyPhoto;
import com.sairo.be.domain.property.repository.PropertyPhotoRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.PendingFiles.PendingFile;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.persistence.EntityManagerFactory;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PropertyPhotoStorageIntegrationTest extends PropertyIntegrationTestBase {
  @Autowired PropertyRepository properties;
  @Autowired PropertyPhotoRepository photos;
  @Autowired PendingFiles deletions;
  @Autowired PropertyGuard guard;
  @Autowired PropertyViewAssembler assembler;
  @Autowired Clock clock;
  @Autowired PlatformTransactionManager transactions;
  @Autowired EntityManagerFactory entityManagers;
  @Autowired PropertyPhotoService service;
  @Autowired OfficeMembershipLock officeLock;
  @Autowired OfficeWriteRestriction writeRestriction;

  // 실제 저장 후 응답 직전의 실패나 경합만 주입한다. 조회·URL 발급은 기존 저장소를 사용한다.
  private PropertyPhotoService whenStored(Consumer<String> afterPut) {
    return serviceWith(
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
        });
  }

  private PropertyPhotoService serviceWith(ObjectStorage storage) {
    return serviceWith(storage, transactions);
  }

  private PropertyPhotoService serviceWith(
      ObjectStorage storage, PlatformTransactionManager transactions) {
    return new PropertyPhotoService(
        properties,
        photos,
        deletions,
        guard,
        assembler,
        storage,
        clock,
        transactions,
        officeLock,
        writeRestriction);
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

    objectStorage.put(key.get(), new byte[] {1}, "image/png");
    makeDue();
    new PropertyPhotoDeletionScheduler(deletions, objectStorage).deletePending();
    assertThat(objectStorage.find(key.get())).isEmpty();
    assertThat(pendingDeletions(key.get())).isZero();
  }

  private void makeDue() {
    jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
  }

  private PendingFile reserved() {
    var file =
        new PendingFile(
            PendingFiles.Kind.PROPERTY_PHOTO, 0, "properties/1/" + UUID.randomUUID() + ".png");
    deletions.reserve(file);
    objectStorage.put(file.objectKey(), new byte[] {1}, "image/png");
    makeDue();
    return file;
  }

  @Test
  void 등록을_커밋하는_동안_정리할_때가_되어도_파일을_지우지_않는다() {
    var file = reserved();
    var scheduler = new PropertyPhotoDeletionScheduler(deletions, objectStorage);

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              deletions.register(file);
              CompletableFuture.runAsync(scheduler::deletePending)
                  .orTimeout(20, TimeUnit.SECONDS)
                  .join();
              assertThat(objectStorage.find(file.objectKey())).isPresent();
            });
    scheduler.deletePending();

    assertThat(objectStorage.find(file.objectKey())).isPresent();
    assertThat(pendingDeletions(file.objectKey())).isZero();
  }

  @Test
  void 정리가_파일을_지운_뒤_결과를_남기지_못하면_늦은_등록을_거절한다() {
    var file = reserved();
    var interrupted =
        new InMemoryObjectStorage() {
          @Override
          public void delete(String key) {
            objectStorage.delete(key);
            throw new IllegalStateException("DELETE response lost");
          }
        };
    new PropertyPhotoDeletionScheduler(deletions, interrupted).deletePending();
    assertThat(pendingDeletions(file.objectKey())).isOne();

    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(status -> deletions.register(file)))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVALID_TRANSITION));
    makeDue();
    new PropertyPhotoDeletionScheduler(deletions, objectStorage).deletePending();
    assertThat(pendingDeletions(file.objectKey())).isZero();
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
    assertThat(pendingDeletions(kept.objectKey())).isZero();
    assertThat(propertyVersion(id)).isEqualTo(2);
  }

  private int pendingDeletions(String key) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM deletion_pending_object WHERE target_type = 'PROPERTY_PHOTO'"
            + " AND object_key = ?",
        Integer.class,
        key);
  }

  @Test
  void 저장소가_삭제에_실패해도_사진은_지우고_파일은_지워질_때까지_다시_시도한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "삭제 재시도", categoryIdOf("OFFICETEL"));
    var photo = service.upload(owner.principal(), id, png(), null, null);
    var broken =
        new InMemoryObjectStorage() {
          @Override
          public void delete(String key) {
            throw new IllegalStateException("DELETE failed");
          }
        };

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> serviceWith(broken).delete(owner.principal(), id, photo.photoId()));

    assertThat(photos.existsById(photo.photoId())).isFalse();
    assertThat(objectStorage.find(photo.objectKey())).isPresent();
    assertThat(pendingDeletions(photo.objectKey())).isOne();
    new PropertyPhotoDeletionScheduler(deletions, broken).deletePending();
    assertThat(pendingDeletions(photo.objectKey())).isOne();

    jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
    new PropertyPhotoDeletionScheduler(deletions, objectStorage).deletePending();
    assertThat(objectStorage.find(photo.objectKey())).isEmpty();
    assertThat(pendingDeletions(photo.objectKey())).isZero();
  }

  private void fill(long id, int count) {
    jdbcTemplate.update(
        "INSERT INTO property_photo (property_id, object_key, sort_order)"
            + " SELECT ?, 'properties/' || ? || '/' || gen_random_uuid() || '.png', n"
            + " FROM generate_series(1, ?) n",
        id,
        id,
        count);
  }

  @Test
  void 나눠_올린_사진은_자리가_없으면_저장소에_쓰기_전에_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "가득 참", categoryIdOf("OFFICETEL"));
    fill(id, 20);
    var key = new AtomicReference<String>();
    var full = whenStored(key::set);

    assertThatThrownBy(
            () ->
                full.finishUpload(
                    owner.principal(), id, png().getBytes(), null, null, Supplier::get))
        .isInstanceOf(BusinessException.class);

    assertThat(key.get()).isNull();
    assertThat(photos.countByPropertyId(id)).isEqualTo(20);
  }

  @Test
  void 등록하지_못한_사진을_지우지_못하면_대기에_남겨_나중에_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "마지막 자리", categoryIdOf("OFFICETEL"));
    fill(id, 19);
    var key = new AtomicReference<String>();
    var racing =
        serviceWith(
            new InMemoryObjectStorage() {
              @Override
              public void put(String stored, byte[] content, String contentType) {
                objectStorage.put(stored, content, contentType);
                key.set(stored);
                fill(id, 1);
              }

              @Override
              public void delete(String stored) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                throw new IllegalStateException("DELETE failed");
              }
            });

    assertThatThrownBy(
            () ->
                racing.finishUpload(
                    owner.principal(), id, png().getBytes(), null, null, Supplier::get))
        .isInstanceOf(BusinessException.class);

    assertThat(photos.countByPropertyId(id)).isEqualTo(20);
    assertThat(objectStorage.find(key.get())).isPresent();
    assertThat(pendingDeletions(key.get())).isOne();
    new PropertyPhotoDeletionScheduler(deletions, objectStorage).deletePending();
    assertThat(objectStorage.find(key.get())).isEmpty();
    assertThat(pendingDeletions(key.get())).isZero();
  }

  @Test
  void 응답이_끊긴_사진도_지우지_못하면_대기에_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "응답 유실과 삭제 실패", categoryIdOf("OFFICETEL"));
    var key = new AtomicReference<String>();
    var broken =
        serviceWith(
            new InMemoryObjectStorage() {
              @Override
              public void put(String stored, byte[] content, String contentType) {
                key.set(stored);
                throw new IllegalStateException("PUT interrupted");
              }

              @Override
              public void delete(String stored) {
                throw new IllegalStateException("DELETE failed");
              }
            });

    assertThatThrownBy(() -> broken.upload(owner.principal(), id, png(), null, null))
        .hasMessage("PUT interrupted");

    assertThat(pendingDeletions(key.get())).isOne();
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
  void 전송_중_소속이_해제되거나_역할이_바뀌거나_탈퇴하면_새_객체만_회수한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "자격 변경", categoryIdOf("OFFICETEL"));
    var author = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var kept = service.upload(author.principal(), id, png(), null, null);
    for (String change :
        java.util.List.of(
            "UPDATE office_membership SET status = 'REVOKED', revoked_at = now(), revoked_by_type ="
                + " 'SELF' WHERE user_id = ?",
            "UPDATE office_membership SET role = 'DEPUTY' WHERE user_id = ?",
            "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id ="
                + " ?")) {
      var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
      var principal = agent.principal();
      var key = new AtomicReference<String>();
      var racing =
          whenStored(
              stored -> {
                key.set(stored);
                assertThat(jdbcTemplate.update(change, principal.userId())).isOne();
              });
      assertThatThrownBy(() -> racing.upload(principal, id, png(), null, null))
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
      assertThat(objectStorage.find(key.get())).isEmpty();
      assertThat(objectStorage.find(kept.objectKey())).isPresent();
      assertThat(photos.countByPropertyId(id)).isOne();
      assertThat(propertyVersion(id)).isEqualTo(2);
    }
  }

  @Test
  void 전송_중_사무소_구독이_종료되면_쓰기를_거부하고_새_객체를_회수한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "쓰기 제한", categoryIdOf("OFFICETEL"));
    var key = new AtomicReference<String>();
    var racing =
        whenStored(
            stored -> {
              key.set(stored);
              jdbcTemplate.update(
                  "INSERT INTO subscription (office_id, plan, status, ended_at) VALUES (?, 'SOLO',"
                      + " 'ENDED', now())",
                  owner.office().getId());
            });
    assertThatThrownBy(() -> racing.upload(owner.principal(), id, png(), null, null))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.OFFICE_WRITE_RESTRICTED));
    assertThat(objectStorage.find(key.get())).isEmpty();
    assertThat(photos.countByPropertyId(id)).isZero();
    assertThat(propertyVersion(id)).isEqualTo(1);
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

  @Test
  void 정렬_순번이_정수_최댓값이면_자동_순번도_최댓값으로_유지하고_새_사진을_끝에_놓는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "최대 순번", categoryIdOf("OFFICETEL"));
    var first = service.upload(owner.principal(), id, png(), null, Integer.MAX_VALUE - 1);
    var second = service.upload(owner.principal(), id, png(), null, null);
    var third = service.upload(owner.principal(), id, png(), null, null);
    assertThat(second.sortOrder()).isEqualTo(Integer.MAX_VALUE);
    assertThat(third.sortOrder()).isEqualTo(Integer.MAX_VALUE);
    assertThat(photos.findByPropertyIdOrderBySortOrderAscIdAsc(id))
        .extracting(PropertyPhoto::getId)
        .containsExactly(first.photoId(), second.photoId(), third.photoId());
  }

  private JpaTransactionManager losingCommitResponse(boolean applied) {
    return new JpaTransactionManager(entityManagers) {
      @Override
      protected void doCommit(DefaultTransactionStatus status) {
        if (applied) {
          super.doCommit(status);
        } else {
          super.doRollback(status);
        }
        throw new DataAccessResourceFailureException("COMMIT response lost");
      }
    };
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 커밋_응답이_끊기면_파일을_지우지_않고_등록되지_않은_것만_나중에_지운다(boolean applied) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "커밋 응답 유실", categoryIdOf("OFFICETEL"));
    var key = new AtomicReference<String>();
    var storage =
        new InMemoryObjectStorage() {
          @Override
          public void put(String stored, byte[] content, String contentType) {
            objectStorage.put(stored, content, contentType);
            key.set(stored);
          }

          @Override
          public void delete(String stored) {
            objectStorage.delete(stored);
          }
        };
    var interrupted = serviceWith(storage, losingCommitResponse(applied));

    assertThatThrownBy(() -> interrupted.upload(owner.principal(), id, png(), null, null))
        .isInstanceOf(DataAccessResourceFailureException.class);

    assertThat(photos.countByPropertyId(id)).isEqualTo(applied ? 1 : 0);
    assertThat(objectStorage.find(key.get())).isPresent();
    assertThat(pendingDeletions(key.get())).isEqualTo(applied ? 0 : 1);
    new PropertyPhotoDeletionScheduler(deletions, objectStorage).deletePending();
    assertThat(objectStorage.find(key.get())).isPresent();

    jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
    new PropertyPhotoDeletionScheduler(deletions, objectStorage).deletePending();
    assertThat(objectStorage.find(key.get()).isPresent()).isEqualTo(applied);
    assertThat(pendingDeletions(key.get())).isZero();
  }

  @Test
  void 전송이_길어져_정리할_때가_된_사진은_등록하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "늦은 등록", categoryIdOf("OFFICETEL"));
    var key = new AtomicReference<String>();
    var slow =
        whenStored(
            stored -> {
              key.set(stored);
              jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
              new PropertyPhotoDeletionScheduler(deletions, objectStorage).deletePending();
            });

    assertThatThrownBy(() -> slow.upload(owner.principal(), id, png(), null, null))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVALID_TRANSITION));

    assertThat(photos.countByPropertyId(id)).isZero();
    assertThat(objectStorage.find(key.get())).isEmpty();
    assertThat(pendingDeletions(key.get())).isZero();
  }
}
