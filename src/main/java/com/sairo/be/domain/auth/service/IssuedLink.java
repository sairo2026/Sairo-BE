package com.sairo.be.domain.auth.service;

import java.time.Instant;

public record IssuedLink(String token, Instant expiresAt) {}
