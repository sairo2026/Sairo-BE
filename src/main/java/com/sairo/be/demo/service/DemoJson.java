package com.sairo.be.demo.service;

import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.LocalDate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

final class DemoJson {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private DemoJson() {}

  static ObjectNode object() {
    return MAPPER.createObjectNode();
  }

  static ArrayNode array() {
    return MAPPER.createArrayNode();
  }

  static String date(LocalDate date) {
    return date.toString();
  }

  static String dateTime(Instant instant) {
    return TimeRules.toDisplayOffset(instant).toString();
  }
}
