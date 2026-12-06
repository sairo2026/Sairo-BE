package com.sairo.be.demo.service;

import java.util.Arrays;
import java.util.Optional;

public enum DemoPersona {
  OWNER("owner", Kind.MEMBER, "demo:gaon:owner"),
  AGENT("agent", Kind.MEMBER, "demo:gaon:agent"),
  AGENT2("agent2", Kind.MEMBER, "demo:gaon:agent2"),
  ASSISTANT("assistant", Kind.MEMBER, "demo:gaon:assistant"),
  PAID_OWNER("paid-owner", Kind.MEMBER, "demo:narae:owner"),
  PAID_AGENT("paid-agent", Kind.MEMBER, "demo:narae:agent"),
  OPS("ops", Kind.OPERATOR, "demo:ops"),
  BILLING("billing", Kind.OPERATOR, "demo:billing");

  public enum Kind {
    MEMBER,
    OPERATOR
  }

  private final String id;
  private final Kind kind;
  private final String providerKey;

  DemoPersona(String id, Kind kind, String providerKey) {
    this.id = id;
    this.kind = kind;
    this.providerKey = providerKey;
  }

  public String id() {
    return id;
  }

  public Kind kind() {
    return kind;
  }

  public String providerKey() {
    return providerKey;
  }

  public boolean isOperator() {
    return kind == Kind.OPERATOR;
  }

  public static Optional<DemoPersona> find(String id) {
    if (id == null) {
      return Optional.empty();
    }
    return Arrays.stream(values()).filter(persona -> persona.id.equals(id)).findFirst();
  }
}
