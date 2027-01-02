package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.repository.ContractReadRepository.ListFilter;
import com.sairo.be.domain.contract.repository.ContractReadRepository.SliceFilter;
import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.ListSort;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

record ContractSliceCursor(String fingerprint) {

  private static final int FINGERPRINT_LENGTH = 32;

  static ContractSliceCursor of(ListFilter filter, SliceFilter extra, ListSort sort) {
    String conditions =
        Stream.of(
                filter.officeId(),
                filter.contractStatus(),
                filter.propertyAddress(),
                filter.partyName(),
                filter.includeExcluded(),
                filter.leaseEndWithinDays(),
                extra.managingMembershipId(),
                extra.signedFrom(),
                extra.signedTo(),
                extra.balanceDueFrom(),
                extra.balanceDueTo(),
                sort.column(),
                sort.descending())
            .map(value -> value == null ? "-" : lengthPrefixed(Objects.toString(value)))
            .collect(Collectors.joining());
    return new ContractSliceCursor(
        HmacSupport.sha256Hex(conditions).substring(0, FINGERPRINT_LENGTH));
  }

  private static String lengthPrefixed(String value) {
    return value.length() + ":" + value;
  }

  String position(String cursor) {
    if (cursor == null) {
      return null;
    }
    int end = cursor.length() - FINGERPRINT_LENGTH - 1;
    if (end <= 0 || !cursor.substring(end).equals("." + fingerprint)) {
      throw CustomerInput.invalid("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.");
    }
    return cursor.substring(0, end);
  }

  String bind(String position) {
    return position == null ? null : position + "." + fingerprint;
  }
}
