package com.sairo.be.demo.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Profile("demo")
@Configuration
@EnableConfigurationProperties(DemoProperties.class)
public class DemoConfig {}
