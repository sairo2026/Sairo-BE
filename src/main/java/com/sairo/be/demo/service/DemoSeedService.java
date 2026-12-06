package com.sairo.be.demo.service;

import com.sairo.be.demo.repository.DemoResetRepository;
import com.sairo.be.demo.repository.DemoWorkspaceRepository;
import com.sairo.be.demo.storage.DemoPhotoFactory;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.support.AdvisoryLock;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("demo")
@Service
public class DemoSeedService {

  static final String LOCK_KEY = "demo:seed";

  public enum Outcome {
    SEEDED,
    SKIPPED,
    RESET_AND_SEEDED
  }

  private final DemoIdentitySeeder identitySeeder;
  private final DemoWorkspaceSeeder workspaceSeeder;
  private final DemoVisitSeeder visitSeeder;
  private final DemoActivitySeeder activitySeeder;
  private final DemoWorkspaceRepository workspaceRepository;
  private final DemoResetRepository resetRepository;
  private final ObjectStorage storage;
  private final AdvisoryLock advisoryLock;
  private final EntityManager entityManager;
  private final TransactionTemplate transactions;
  private final Clock clock;

  public DemoSeedService(
      DemoIdentitySeeder identitySeeder,
      DemoWorkspaceSeeder workspaceSeeder,
      DemoVisitSeeder visitSeeder,
      DemoActivitySeeder activitySeeder,
      DemoWorkspaceRepository workspaceRepository,
      DemoResetRepository resetRepository,
      ObjectStorage storage,
      AdvisoryLock advisoryLock,
      EntityManager entityManager,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.identitySeeder = identitySeeder;
    this.workspaceSeeder = workspaceSeeder;
    this.visitSeeder = visitSeeder;
    this.activitySeeder = activitySeeder;
    this.workspaceRepository = workspaceRepository;
    this.resetRepository = resetRepository;
    this.storage = storage;
    this.advisoryLock = advisoryLock;
    this.entityManager = entityManager;
    this.transactions = new TransactionTemplate(transactionManager);
    this.clock = clock;
  }

  public Outcome run(boolean reset) {
    List<String> staleKeys = new ArrayList<>();
    Outcome outcome =
        transactions.execute(
            status -> {
              advisoryLock.lockForTransaction(LOCK_KEY);
              DemoTimeline time = DemoTimeline.of(clock);
              DemoIdentity identity = identitySeeder.ensure(time);
              boolean exists = workspaceRepository.hasWorkspace(identity.officeIds());
              if (exists && !reset) {
                return Outcome.SKIPPED;
              }
              if (exists) {
                staleKeys.addAll(resetRepository.photoKeys(identity.officeIds()));
                resetRepository.deleteWorkspace(identity.officeIds());
              }
              seed(identity, time);
              return exists ? Outcome.RESET_AND_SEEDED : Outcome.SEEDED;
            });
    staleKeys.forEach(storage::delete);
    restorePhotos();
    return outcome;
  }

  public void restorePhotos() {
    List<DemoWorkspaceRepository.PhotoRow> photos =
        transactions.execute(
            status -> {
              List<Long> officeIds = identitySeeder.existingOfficeIds();
              return officeIds.isEmpty() ? List.of() : workspaceRepository.photos(officeIds);
            });
    if (photos == null) {
      return;
    }
    for (DemoWorkspaceRepository.PhotoRow photo : photos) {
      storage.put(photo.objectKey(), DemoPhotoFactory.png(photo.objectKey()), "image/png");
    }
  }

  private void seed(DemoIdentity identity, DemoTimeline time) {
    List<Long> taskIds = new ArrayList<>();
    DemoWorkspace gaon = workspaceSeeder.seedGaon(identity.gaon(), time, taskIds);
    flushAndClear();
    Map<String, Long> gaonVisits = visitSeeder.seedGaon(gaon, time);
    flushAndClear();
    DemoWorkspace narae = workspaceSeeder.seedNarae(identity.narae(), time, taskIds);
    flushAndClear();
    Map<String, Long> naraeVisits = visitSeeder.seedNarae(narae, time);
    flushAndClear();
    activitySeeder.seedGaon(gaon, gaonVisits, time);
    activitySeeder.seedNarae(narae, naraeVisits, time);
    flushAndClear();
    workspaceSeeder.backdate(gaon, DemoCatalog.gaonCustomers(), DemoCatalog.gaonProperties());
    workspaceSeeder.backdate(narae, DemoCatalog.naraeCustomers(), DemoCatalog.naraeProperties());
    for (Long taskId : taskIds) {
      workspaceRepository.backdateTask(taskId, time.ago(Duration.ofDays(2)));
    }
  }

  private void flushAndClear() {
    entityManager.flush();
    entityManager.clear();
  }
}
