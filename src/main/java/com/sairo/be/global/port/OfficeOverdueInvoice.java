package com.sairo.be.global.port;

public interface OfficeOverdueInvoice {

  State state(Long officeId);

  enum State {
    UNPAID,
    ENDED,
    UNDETERMINED
  }
}
