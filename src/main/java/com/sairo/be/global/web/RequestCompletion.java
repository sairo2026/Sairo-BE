package com.sairo.be.global.web;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;
import java.util.concurrent.atomic.AtomicBoolean;

final class RequestCompletion {

  private RequestCompletion() {}

  static void whenAnswered(HttpServletRequest request, Runnable measure) {
    if (!request.isAsyncStarted()) {
      measure.run();
      return;
    }
    request.getAsyncContext().addListener(new Once(measure));
  }

  private static final class Once implements AsyncListener {

    private final Runnable measure;
    private final AtomicBoolean measured = new AtomicBoolean();

    private Once(Runnable measure) {
      this.measure = measure;
    }

    @Override
    public void onComplete(AsyncEvent event) {
      if (measured.compareAndSet(false, true)) {
        measure.run();
      }
    }

    @Override
    public void onTimeout(AsyncEvent event) {}

    @Override
    public void onError(AsyncEvent event) {}

    @Override
    public void onStartAsync(AsyncEvent event) {
      event.getAsyncContext().addListener(this);
    }
  }
}
