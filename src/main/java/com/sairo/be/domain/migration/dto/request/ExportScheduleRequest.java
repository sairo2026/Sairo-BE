package com.sairo.be.domain.migration.dto.request;

import java.util.List;

public record ExportScheduleRequest(boolean enabled, String frequency, List<String> tables) {}
