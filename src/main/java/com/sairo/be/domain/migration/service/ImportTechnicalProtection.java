package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportTechnicalProtection {

  public static final int MAX_EXECUTING_PER_OFFICE = 2;

  private final ImportBatchJdbcRepository jdbcRepository;

  public ImportTechnicalProtection(ImportBatchJdbcRepository jdbcRepository) {
    this.jdbcRepository = jdbcRepository;
  }

  public void requireExecutionSlot(long officeId) {
    if (jdbcRepository.countExecuting(officeId) >= MAX_EXECUTING_PER_OFFICE) {
      throw new BusinessException(ErrorCode.RATE_LIMITED);
    }
  }
}
