package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.BuildingLookup.AreaReason;
import com.sairo.be.domain.property.dto.response.BuildingLookup.AreaRow;
import com.sairo.be.domain.property.dto.response.BuildingLookup.AreaValue;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Ledger;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Unit;
import com.sairo.be.domain.property.dto.response.BuildingLookup.UnitArea;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Units;
import com.sairo.be.domain.property.service.BuildingRegisterClient.TitleRow;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class BuildingAreaRules {

  static final String MAIN = "MAIN";
  static final String ATTACHED = "ATTACHED";
  static final String UNKNOWN = "UNKNOWN";
  static final String EXCLUSIVE = "EXCLUSIVE";
  static final String COMMON = "COMMON";
  static final int UNIT_LIMIT = 500;

  private static final Pattern FIRST_NUMBER = Pattern.compile("[0-9]+");
  private static final Comparator<String> NATURAL =
      Comparator.comparing(
              (String value) -> {
                Matcher matcher = FIRST_NUMBER.matcher(value);
                return matcher.find()
                    ? matcher.group().length() > 9
                        ? Long.MAX_VALUE
                        : Long.parseLong(matcher.group())
                    : Long.MAX_VALUE;
              })
          .thenComparing(Comparator.naturalOrder());

  private BuildingAreaRules() {}

  static AreaValue recorded(BigDecimal area, String label) {
    if (area == null || area.signum() <= 0) {
      return AreaValue.missing(AreaReason.NOT_RECORDED, label + "이(가) 대장에 기재되어 있지 않습니다.");
    }
    return AreaValue.of(area);
  }

  static String mainAttach(String code, String name) {
    if ("0".equals(code) || "주건축물".equals(name)) {
      return MAIN;
    }
    if ("1".equals(code) || "부속건축물".equals(name)) {
      return ATTACHED;
    }
    return UNKNOWN;
  }

  static boolean attachConflict(String code, String name) {
    if (code == null || name == null) {
      return false;
    }
    String byCode = "0".equals(code) ? MAIN : "1".equals(code) ? ATTACHED : "?";
    String byName = "주건축물".equals(name) ? MAIN : "부속건축물".equals(name) ? ATTACHED : "?";
    return !byCode.equals(byName);
  }

  static boolean exposPubuseConflict(String code, String name) {
    if (code == null || name == null) {
      return false;
    }
    String byCode = "1".equals(code) ? EXCLUSIVE : "2".equals(code) ? COMMON : "?";
    String byName = "전유".equals(name) ? EXCLUSIVE : "공용".equals(name) ? COMMON : "?";
    return !byCode.equals(byName);
  }

  static String exposPubuse(String code, String name) {
    if ("1".equals(code) || "전유".equals(name)) {
      return EXCLUSIVE;
    }
    if ("2".equals(code) || "공용".equals(name)) {
      return COMMON;
    }
    return null;
  }

  static String isoDate(String yyyymmdd) {
    if (yyyymmdd == null || yyyymmdd.length() != 8) {
      return null;
    }
    try {
      return LocalDate.of(
              Integer.parseInt(yyyymmdd.substring(0, 4)),
              Integer.parseInt(yyyymmdd.substring(4, 6)),
              Integer.parseInt(yyyymmdd.substring(6, 8)))
          .toString();
    } catch (NumberFormatException | DateTimeException ex) {
      return null;
    }
  }

  static List<Ledger> ledgers(List<TitleRow> rows) {
    return rows.stream()
        .map(
            row ->
                new Ledger(
                    row.ledgerKey(),
                    row.buildingName(),
                    row.dongName(),
                    row.ledgerKind(),
                    mainAttach(row.mainAttachCode(), row.mainAttachName()),
                    row.mainPurpose(),
                    row.otherPurpose(),
                    isoDate(row.approvalDate()),
                    row.roadAddress(),
                    row.jibunAddress(),
                    recorded(row.landArea(), "대지면적"),
                    recorded(row.grossFloorArea(), "연면적"),
                    isoDate(row.sourceDate())))
        .toList();
  }

  private record UnitKey(String buildingName, String dongName, String unitName) {}

  static Units units(
      List<BuildingRegisterClient.AreaRow> rows, String dongName, boolean pageComplete) {
    Map<UnitKey, Set<String>> floors = new LinkedHashMap<>();
    Set<String> dongs = new LinkedHashSet<>();
    for (var row : rows) {
      if (row.dongName() != null) {
        dongs.add(row.dongName());
      }
      if (row.unitName() == null || !matches(dongName, row.dongName())) {
        continue;
      }
      Set<String> unitFloors =
          floors.computeIfAbsent(
              new UnitKey(row.buildingName(), row.dongName(), row.unitName()),
              key -> new LinkedHashSet<>());
      if (row.floorName() != null
          && EXCLUSIVE.equals(exposPubuse(row.exposPubuseCode(), row.exposPubuseName()))) {
        unitFloors.add(row.floorName());
      }
    }
    List<Unit> units =
        floors.entrySet().stream()
            .map(
                entry ->
                    new Unit(
                        entry.getKey().buildingName(),
                        entry.getKey().dongName(),
                        entry.getKey().unitName(),
                        List.copyOf(entry.getValue())))
            .sorted(
                Comparator.comparing((Unit unit) -> Objects.toString(unit.dongName(), ""), NATURAL)
                    .thenComparing(unit -> Objects.toString(unit.unitName(), ""), NATURAL))
            .toList();
    boolean truncated = units.size() > UNIT_LIMIT;
    boolean complete = pageComplete && !truncated;
    String incomplete = null;
    if (!complete) {
      incomplete =
          dongName == null
              ? "호가 많아 일부만 조회했습니다. 동을 선택한 뒤 다시 조회해 주세요."
              : "호가 많아 일부만 조회했습니다. 호 이름을 직접 입력해 주세요.";
    }
    return Units.ok(
        truncated ? units.subList(0, UNIT_LIMIT) : units,
        dongs.stream().sorted(NATURAL).toList(),
        complete,
        incomplete);
  }

  private static boolean selected(
      BuildingRegisterClient.AreaRow row, String dongName, String unitName, String buildingName) {
    return row.unitName() != null
        && row.unitName().equals(unitName)
        && matches(dongName, row.dongName())
        && (buildingName == null || buildingName.equals(row.buildingName()))
        && exposPubuse(row.exposPubuseCode(), row.exposPubuseName()) != null;
  }

  static boolean hasUncomparableUnitRow(
      List<BuildingRegisterClient.AreaRow> rows,
      String dongName,
      String unitName,
      String buildingName) {
    boolean dongRequested = dongName != null && !dongName.isBlank();
    for (var row : rows) {
      if (row.unitName() == null
          || !row.unitName().equals(unitName)
          || !EXCLUSIVE.equals(exposPubuse(row.exposPubuseCode(), row.exposPubuseName()))) {
        continue;
      }
      if ((dongRequested && row.dongName() == null)
          || (buildingName != null && row.buildingName() == null)) {
        return true;
      }
    }
    return false;
  }

  static boolean hasInconsistentUnitIdentity(List<BuildingRegisterClient.AreaRow> rows) {
    Map<String, boolean[]> seen = new LinkedHashMap<>();
    for (var row : rows) {
      if (row.unitName() == null
          || !EXCLUSIVE.equals(exposPubuse(row.exposPubuseCode(), row.exposPubuseName()))) {
        continue;
      }
      boolean[] flags = seen.computeIfAbsent(row.unitName(), key -> new boolean[6]);
      flags[row.buildingName() == null ? 0 : 1] = true;
      flags[row.dongName() == null ? 2 : 3] = true;
      flags[row.floorName() == null ? 4 : 5] = true;
    }
    return seen.values().stream()
        .anyMatch(
            flags -> (flags[0] && flags[1]) || (flags[2] && flags[3]) || (flags[4] && flags[5]));
  }

  static boolean hasUncomparableDongRow(
      List<BuildingRegisterClient.AreaRow> rows, String dongName) {
    if (dongName == null || dongName.isBlank()) {
      return false;
    }
    return rows.stream().anyMatch(row -> row.unitName() != null && row.dongName() == null);
  }

  static boolean hasUnreadableExclusiveArea(
      List<BuildingRegisterClient.AreaRow> rows,
      String dongName,
      String unitName,
      String buildingName) {
    Map<UnitKey, int[]> counts = new LinkedHashMap<>();
    for (var row : rows) {
      if (!selected(row, dongName, unitName, buildingName)
          || !EXCLUSIVE.equals(exposPubuse(row.exposPubuseCode(), row.exposPubuseName()))
          || ATTACHED.equals(mainAttach(row.mainAttachCode(), row.mainAttachName()))) {
        continue;
      }
      if (row.area() == null) {
        return true;
      }
      int[] count =
          counts.computeIfAbsent(
              new UnitKey(row.buildingName(), row.dongName(), row.unitName()), key -> new int[2]);
      count[row.area().signum() > 0 ? 0 : 1]++;
    }
    return counts.values().stream().anyMatch(count -> count[0] > 0 && count[1] > 0);
  }

  static List<UnitArea> unitAreas(
      List<BuildingRegisterClient.AreaRow> rows,
      String dongName,
      String unitName,
      String buildingName) {
    Map<UnitKey, List<BuildingRegisterClient.AreaRow>> groups = new LinkedHashMap<>();
    for (var row : rows) {
      if (!selected(row, dongName, unitName, buildingName)) {
        continue;
      }
      groups
          .computeIfAbsent(
              new UnitKey(row.buildingName(), row.dongName(), row.unitName()),
              key -> new ArrayList<>())
          .add(row);
    }
    return groups.entrySet().stream()
        .map(entry -> unitArea(entry.getKey(), entry.getValue()))
        .toList();
  }

  private static UnitArea unitArea(UnitKey key, List<BuildingRegisterClient.AreaRow> rows) {
    List<AreaRow> details = new ArrayList<>();
    BigDecimal exclusive = BigDecimal.ZERO;
    boolean hasMainExclusive = false;
    String ledger = null;
    boolean ambiguousLedger = false;
    boolean hasUnclassifiedExclusive = false;
    for (var row : rows) {
      String kind = exposPubuse(row.exposPubuseCode(), row.exposPubuseName());
      String attach = mainAttach(row.mainAttachCode(), row.mainAttachName());
      BigDecimal area = row.area() == null || row.area().signum() <= 0 ? null : row.area();
      details.add(
          new AreaRow(
              row.floorName(),
              kind,
              attach,
              row.mainPurpose(),
              row.otherPurpose(),
              area,
              area == null ? null : AreaValue.of(area).pyeong()));
      if (EXCLUSIVE.equals(kind) && area != null) {
        if (MAIN.equals(attach)) {
          if (hasMainExclusive && (ledger == null || !ledger.equals(row.ledgerKey()))) {
            ambiguousLedger = true;
          }
          ledger = row.ledgerKey();
          exclusive = exclusive.add(area);
          hasMainExclusive = true;
        } else if (UNKNOWN.equals(attach)) {
          hasUnclassifiedExclusive = true;
        }
      }
    }
    AreaValue exclusiveArea;
    if (ambiguousLedger) {
      exclusiveArea = AreaValue.missing(AreaReason.AMBIGUOUS, "한 호의 전유면적인지 확인할 수 없어 합산하지 않았습니다.");
    } else if (hasMainExclusive && !hasUnclassifiedExclusive) {
      exclusiveArea = AreaValue.of(normalize(exclusive));
    } else if (hasUnclassifiedExclusive) {
      exclusiveArea =
          AreaValue.missing(AreaReason.AMBIGUOUS, "주건축물과 부속건축물 구분이 없는 전유면적이 있어 합산하지 않았습니다.");
    } else {
      exclusiveArea = AreaValue.missing(AreaReason.NOT_RECORDED, "전용면적이 대장에 기재되어 있지 않습니다.");
    }
    AreaValue supplyArea =
        AreaValue.missing(AreaReason.NOT_PROVIDED, "건축물대장 전유공용면적 자료에는 공급면적이 따로 제공되지 않습니다.");
    return new UnitArea(
        key.buildingName(),
        key.dongName(),
        key.unitName(),
        exclusiveArea,
        supplyArea,
        details,
        earliestDate(rows));
  }

  private static String earliestDate(List<BuildingRegisterClient.AreaRow> rows) {
    String earliest = null;
    for (var row : rows) {
      String date = isoDate(row.sourceDate());
      if (date == null) {
        return null;
      }
      if (earliest == null || date.compareTo(earliest) < 0) {
        earliest = date;
      }
    }
    return earliest;
  }

  private static BigDecimal normalize(BigDecimal value) {
    BigDecimal stripped = value.stripTrailingZeros();
    return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
  }

  private static boolean matches(String requested, String actual) {
    return requested == null || requested.isBlank() || requested.strip().equals(actual);
  }
}
