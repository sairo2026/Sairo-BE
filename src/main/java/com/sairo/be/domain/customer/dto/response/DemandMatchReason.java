package com.sairo.be.domain.customer.dto.response;

public record DemandMatchReason(Criterion criterion, Result result) {

  public enum Criterion {
    DEAL_TYPE,
    CATEGORY,
    SALE_PRICE,
    DEPOSIT,
    MONTHLY_RENT,
    AREA,
    REGION,
    MOVE_IN
  }

  public enum Result {
    MATCH,
    CHECK
  }
}
