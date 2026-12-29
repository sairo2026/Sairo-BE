package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.DemandMatchReason;
import com.sairo.be.domain.customer.dto.response.DemandMatchReason.Criterion;
import com.sairo.be.domain.customer.dto.response.DemandMatchReason.Result;
import com.sairo.be.domain.customer.repository.CustomerReadRepository.ConditionRow;
import com.sairo.be.domain.customer.repository.DemandMatchRepository.PropertyRow;
import com.sairo.be.domain.customer.repository.DemandMatchRepository.RegionWord;
import com.sairo.be.domain.property.service.PropertySearchRegion;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

final class DemandMatchRules {

  private static final Pattern SPACES = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
  private static final Pattern PUNCTUATION = Pattern.compile("[(),]");

  private DemandMatchRules() {}

  static List<List<RegionWord>> regionWords(List<String> regions) {
    return regions.stream()
        .map(DemandMatchRules::words)
        .filter(words -> !words.isEmpty())
        .map(
            words ->
                words.stream()
                    .map(word -> new RegionWord(word, PropertySearchRegion.provinceAliases(word)))
                    .toList())
        .toList();
  }

  static String addressWords(String address) {
    if (address == null) {
      return "";
    }
    List<String> words = words(PUNCTUATION.matcher(address).replaceAll(" "));
    if (words.isEmpty()) {
      return "";
    }
    List<String> all = new ArrayList<>(PropertySearchRegion.provinceAliases(words.getFirst()));
    all.addAll(words);
    return " " + String.join(" ", all);
  }

  static List<DemandMatchReason> reasons(
      ConditionRow condition, boolean hasRegions, PropertyRow property) {
    boolean sale = "SALE".equals(condition.dealType());
    boolean monthly = "MONTHLY".equals(condition.dealType());
    List<DemandMatchReason> reasons = new ArrayList<>();
    add(reasons, Criterion.DEAL_TYPE, true);
    if (condition.categoryId() != null) {
      add(reasons, Criterion.CATEGORY, true);
    }
    if (sale && (condition.priceMin() != null || condition.priceMax() != null)) {
      add(reasons, Criterion.SALE_PRICE, property.salePrice() != null);
    }
    if (!sale && (condition.depositMin() != null || condition.depositMax() != null)) {
      add(reasons, Criterion.DEPOSIT, property.depositAmount() != null);
    }
    if (monthly && (condition.rentMin() != null || condition.rentMax() != null)) {
      add(reasons, Criterion.MONTHLY_RENT, property.monthlyRentAmount() != null);
    }
    if (condition.areaMin() != null || condition.areaMax() != null) {
      add(reasons, Criterion.AREA, property.exclusiveArea() != null);
    }
    if (hasRegions) {
      add(reasons, Criterion.REGION, !addressWords(property.address()).isEmpty());
    }
    if (condition.moveInDate() != null) {
      add(
          reasons,
          Criterion.MOVE_IN,
          property.moveInDate() != null && !property.moveInDate().isAfter(condition.moveInDate()));
    }
    return List.copyOf(reasons);
  }

  private static void add(List<DemandMatchReason> reasons, Criterion criterion, boolean known) {
    reasons.add(new DemandMatchReason(criterion, known ? Result.MATCH : Result.CHECK));
  }

  private static List<String> words(String text) {
    return Arrays.stream(SPACES.split(text.strip().toLowerCase(java.util.Locale.ROOT)))
        .filter(word -> !word.isEmpty())
        .toList();
  }
}
