package com.sairo.be.domain.home.dto.response;

import com.sairo.be.domain.home.dto.response.HomeSummaryResponse.CalendarDay;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;

public record HomeCalendarResponse(
    LocalDate date,
    List<CalendarDay> monthDays,
    List<Visit> visits,
    long visitTotal,
    List<Task> tasks) {

  public record Visit(
      Long scheduleItemId,
      Long coordinationId,
      OffsetDateTime scheduledStartAt,
      OffsetDateTime scheduledEndAt,
      String propertyName,
      String status) {}

  public record Task(
      Long taskId,
      String title,
      LocalDate dueDate,
      LocalTime dueTime,
      String sourceType,
      Long sourceId) {}
}
