package com.sairo.be.domain.property.service;

import com.sairo.be.global.error.BusinessException;
import java.util.concurrent.Semaphore;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class PhotoCompletionSlots {

  private static final int MAX_COMPLETING = 2;
  private static final int RETRY_SECONDS = 2;

  private final Semaphore slots = new Semaphore(MAX_COMPLETING);

  public void acquire() {
    if (!slots.tryAcquire()) {
      throw BusinessException.rateLimited(RETRY_SECONDS);
    }
  }

  public void release() {
    slots.release();
  }
}
