package com.sairo.be.domain.visit.controller;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record PublicLinkBody<T>(@NotBlank @Size(max = 512) String token, T payload) {

  public T requiredPayload() {
    if (payload == null) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return payload;
  }

  @Override
  public String toString() {
    return "PublicLinkBody[redacted]";
  }
}
