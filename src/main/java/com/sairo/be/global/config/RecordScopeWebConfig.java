package com.sairo.be.global.config;

import com.sairo.be.global.security.scope.RecordScopeRequestAdvice;
import com.sairo.be.global.security.scope.RecordScopeResponseAdvice;
import java.util.List;
import org.springframework.boot.webmvc.autoconfigure.WebMvcRegistrations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

@Profile("!migrate")
@Configuration(proxyBeanMethods = false)
public class RecordScopeWebConfig {

  @Bean
  WebMvcRegistrations recordScopeRegistrations(
      RecordScopeRequestAdvice requestAdvice, RecordScopeResponseAdvice responseAdvice) {
    return new WebMvcRegistrations() {
      @Override
      public RequestMappingHandlerAdapter getRequestMappingHandlerAdapter() {
        RequestMappingHandlerAdapter adapter = new RequestMappingHandlerAdapter();
        adapter.setRequestBodyAdvice(List.of(requestAdvice));
        adapter.setResponseBodyAdvice(List.of(responseAdvice));
        return adapter;
      }
    };
  }
}
