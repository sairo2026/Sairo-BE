package com.sairo.be.domain.property.service;

import java.util.function.Function;

public record BuildingUpstream<T>(Outcome outcome, T value) {

  public enum Outcome {
    OK,
    EMPTY,
    UNAVAILABLE,
    LIMITED
  }

  public <U> BuildingUpstream<U> flatMap(Function<T, BuildingUpstream<U>> mapper) {
    return outcome == Outcome.OK ? mapper.apply(value) : new BuildingUpstream<>(outcome, null);
  }

  public static <T> BuildingUpstream<T> ok(T value) {
    return new BuildingUpstream<>(Outcome.OK, value);
  }

  public static <T> BuildingUpstream<T> empty() {
    return new BuildingUpstream<>(Outcome.EMPTY, null);
  }

  public static <T> BuildingUpstream<T> unavailable() {
    return new BuildingUpstream<>(Outcome.UNAVAILABLE, null);
  }

  public static <T> BuildingUpstream<T> limited() {
    return new BuildingUpstream<>(Outcome.LIMITED, null);
  }
}
