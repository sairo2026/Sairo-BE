package com.sairo.be.domain.visit.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 호환 서버와 클라이언트를 배포한 뒤에만 미연결 조율을 허용한다. */
@Profile("!migrate")
@Component
public record DeferredCustomerPolicy(
    @Value("${sairo.visit.deferred-customer-enabled:false}") boolean enabled) {}
