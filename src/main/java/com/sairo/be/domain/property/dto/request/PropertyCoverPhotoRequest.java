package com.sairo.be.domain.property.dto.request;

import jakarta.validation.constraints.NotNull;

public record PropertyCoverPhotoRequest(@NotNull Long photoId) {}
