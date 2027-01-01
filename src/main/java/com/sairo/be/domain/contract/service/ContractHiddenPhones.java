package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.entity.PartyInput;
import com.sairo.be.domain.contract.entity.PartyRow;
import com.sairo.be.domain.contract.entity.PartySide;
import com.sairo.be.domain.contract.service.ContractInput.Parsed;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.security.scope.RecordScope.Target;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
class ContractHiddenPhones {

  private final RecordScope recordScope;

  ContractHiddenPhones(RecordScope recordScope) {
    this.recordScope = recordScope;
  }

  Parsed keep(StaffPrincipal principal, Parsed parsed, List<PartyRow> stored) {
    if (recordScope.member(principal) == null) {
      return parsed;
    }
    List<PartyRow> linked =
        stored.stream().filter(row -> row.customerId() != null && row.phone() != null).toList();
    Set<Long> visible =
        recordScope.visible(
            principal, Target.CUSTOMER, linked.stream().map(PartyRow::customerId).toList());
    List<PartyRow> hidden =
        linked.stream().filter(row -> !visible.contains(row.customerId())).toList();
    return new Parsed(
        parsed.values(),
        keep(PartySide.SELLER_LANDLORD, parsed.sellers(), hidden),
        keep(PartySide.BUYER_TENANT, parsed.buyers(), hidden));
  }

  private static List<PartyInput> keep(
      PartySide side, List<PartyInput> inputs, List<PartyRow> hidden) {
    return inputs == null
        ? null
        : inputs.stream()
            .map(
                input ->
                    input.phone() != null
                        ? input
                        : hidden.stream()
                            .filter(row -> row.side() == side)
                            .filter(row -> row.customerId().equals(input.customerId()))
                            .filter(
                                row ->
                                    input.partyId() == null
                                        || Objects.equals(row.id(), input.partyId()))
                            .findFirst()
                            .map(
                                row ->
                                    new PartyInput(
                                        input.partyId(),
                                        input.sequenceNo(),
                                        input.name(),
                                        row.phone(),
                                        input.customerId()))
                            .orElse(input))
            .toList();
  }
}
