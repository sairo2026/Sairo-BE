package com.sairo.be.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sairo.demo")
public record DemoProperties(boolean seedEnabled, boolean reset, String loginTokens) {}
