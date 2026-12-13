package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.entity.PartyInput;
import com.sairo.be.domain.contract.entity.PartyRow;
import com.sairo.be.domain.contract.entity.PartySide;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

final class ContractPartyConsent {

  private ContractPartyConsent() {}

  static boolean hasDraftAdditions(
      PartySide side, List<PartyInput> inputs, List<PartyRow> current) {
    if (inputs == null || inputs.isEmpty()) {
      return false;
    }
    List<PartyRow> available = new ArrayList<>();
    current.stream().filter(row -> row.side() == side).forEach(available::add);
    List<PartyInput> legacy = new ArrayList<>();
    boolean additions = false;
    for (PartyInput input : inputs) {
      if (input.partyId() == null) {
        legacy.add(input);
        continue;
      }
      PartyRow existing =
          available.stream()
              .filter(row -> row.id().equals(input.partyId()))
              .findFirst()
              .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_CONTRACT_PARTY));
      available.remove(existing);
      additions |= addsData(input, existing);
    }

    // 기존 배열 형식은 먼저 동일한 행을 보존하고, 나머지는 한 당사자로 식별될 때만 정정으로 본다.
    List<PartyInput> corrections = new ArrayList<>();
    for (PartyInput input : legacy) {
      PartyRow unchanged =
          available.stream().filter(row -> unchanged(input, row)).findFirst().orElse(null);
      if (unchanged == null) {
        corrections.add(input);
      } else {
        available.remove(unchanged);
      }
    }
    for (PartyInput input : corrections) {
      List<PartyRow> matches =
          available.stream().filter(row -> identifies(input, row)).limit(2).toList();
      if (matches.size() != 1) {
        return true;
      }
      PartyRow existing = matches.getFirst();
      available.remove(existing);
      additions |= addsData(input, existing);
    }
    return additions;
  }

  static boolean addsData(PartyInput input, PartyRow existing) {
    return existing == null
        || (input.phone() != null && existing.phone() == null)
        || (input.customerId() != null && !input.customerId().equals(existing.customerId()))
        || (input.customerId() == null
            && input.phone() != null
            && !input.phone().equals(existing.phone())
            && !input.name().equals(existing.name()));
  }

  private static boolean unchanged(PartyInput input, PartyRow existing) {
    return input.name().equals(existing.name())
        && Objects.equals(input.phone(), existing.phone())
        && Objects.equals(input.customerId(), existing.customerId());
  }

  private static boolean identifies(PartyInput input, PartyRow existing) {
    return input.name().equals(existing.name())
        || (input.phone() != null && input.phone().equals(existing.phone()))
        || (input.customerId() != null && input.customerId().equals(existing.customerId()));
  }
}
