package com.sairo.be.domain.migration.service;

final class ImportRowRejectedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  ImportRowRejectedException(String summary) {
    super(summary, null, false, false);
  }
}
