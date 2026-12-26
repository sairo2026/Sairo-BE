package com.sairo.be.domain.auth.service;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Profile("!migrate")
@Configuration
@EnableConfigurationProperties(MobileProperties.class)
public class MobileConfig {}
