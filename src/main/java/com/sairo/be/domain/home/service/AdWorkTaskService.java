package com.sairo.be.domain.home.service;

import com.sairo.be.domain.home.entity.TaskSourceType;
import com.sairo.be.domain.home.entity.TaskStatus;
import com.sairo.be.domain.home.repository.TaskRepository;
import com.sairo.be.domain.home.repository.TaskRepository.TaskRow;
import com.sairo.be.domain.home.repository.TaskRepository.TaskValues;
import com.sairo.be.global.port.AdWorkTasks;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class AdWorkTaskService implements AdWorkTasks {

  private final TaskRepository tasks;
  private final Clock clock;

  public AdWorkTaskService(TaskRepository tasks, Clock clock) {
    this.tasks = tasks;
    this.clock = clock;
  }

  @Override
  public Long open(Long officeId, Long assigneeMembershipId, Long propertyId, String title) {
    Instant now = now();
    return tasks.insert(
        officeId,
        new TaskValues(
            title,
            assigneeMembershipId,
            TimeRules.displayDate(now),
            null,
            null,
            propertyId,
            null,
            TaskStatus.TODO.name(),
            null),
        TaskSourceType.MANUAL.name(),
        null,
        now);
  }

  @Override
  public boolean retitle(Long officeId, Long taskId, String title) {
    Optional<TaskRow> open = lockOpen(officeId, taskId);
    open.filter(row -> !row.title().equals(title))
        .ifPresent(row -> save(row, title, row.assigneeMembershipId(), TaskStatus.TODO));
    return open.isPresent();
  }

  @Override
  public boolean reassign(Long officeId, Long taskId, Long fromMembershipId, Long toMembershipId) {
    Optional<TaskRow> open =
        lockOpen(officeId, taskId)
            .filter(row -> row.assigneeMembershipId().equals(fromMembershipId));
    open.ifPresent(row -> save(row, row.title(), toMembershipId, TaskStatus.TODO));
    return open.isPresent();
  }

  @Override
  public void complete(Long officeId, Long taskId) {
    lockOpen(officeId, taskId)
        .ifPresent(row -> save(row, row.title(), row.assigneeMembershipId(), TaskStatus.DONE));
  }

  private Optional<TaskRow> lockOpen(Long officeId, Long taskId) {
    return tasks.lock(officeId, taskId).filter(row -> TaskStatus.TODO.name().equals(row.status()));
  }

  private void save(TaskRow row, String title, Long assignee, TaskStatus status) {
    Instant now = now();
    tasks.update(
        row.id(),
        new TaskValues(
            title,
            assignee,
            row.dueDate(),
            row.dueTime(),
            row.relatedCustomerId(),
            row.relatedPropertyId(),
            row.memo(),
            status.name(),
            status == TaskStatus.DONE ? now : null),
        now);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
