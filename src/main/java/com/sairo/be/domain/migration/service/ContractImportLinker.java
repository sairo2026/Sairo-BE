package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.contract.entity.PartySide;
import com.sairo.be.domain.contract.service.ContractImportService;
import com.sairo.be.domain.customer.repository.CustomerImportRepository.ContactKey;
import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository;
import com.sairo.be.domain.migration.service.NormalizedRow.RowWarning;
import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import com.sairo.be.domain.property.service.PropertyImportService;
import com.sairo.be.domain.property.service.PropertyImportService.AddressKey;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ContractImportLinker {

  static final String CUSTOMER_LINK_REQUIRED = "CUSTOMER_LINK_REQUIRED";
  static final String CUSTOMER_NOT_LINKED = "CUSTOMER_NOT_LINKED";
  private static final int CHUNK = 500;
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");
  private static final Pattern NON_DIGIT = Pattern.compile("\\D");

  private final ImportLinkJdbcRepository linkRepository;
  private final PropertyImportService propertyImportService;
  private final CustomerImportService customerImportService;
  private final ContractImportService contractImportService;
  private final PropertyManagerLinker managerLinker;
  private final Clock clock;

  public ContractImportLinker(
      ImportLinkJdbcRepository linkRepository,
      PropertyImportService propertyImportService,
      CustomerImportService customerImportService,
      ContractImportService contractImportService,
      PropertyManagerLinker managerLinker,
      Clock clock) {
    this.linkRepository = linkRepository;
    this.propertyImportService = propertyImportService;
    this.customerImportService = customerImportService;
    this.contractImportService = contractImportService;
    this.managerLinker = managerLinker;
    this.clock = clock;
  }

  private record Lookup(
      Map<String, Long> properties,
      Map<AddressKey, List<Long>> addresses,
      Map<String, Long> customers,
      Map<ContactKey, Set<Long>> contacts,
      boolean recovery) {}

  public List<NormalizedRow> link(long officeId, ImportLoadedData data, List<NormalizedRow> rows) {
    var type = data.batch().getTargetType();
    boolean recovery = ReimportSheets.verify(type, data.sheet().headers(), data::targetOf);
    if (type == ImportTargetType.PROPERTY) {
      return recovery
          ? managerLinker.linkRecovery(officeId, rows)
          : managerLinker.link(officeId, rows);
    }
    if (type != ImportTargetType.CONTRACT) {
      return rows;
    }
    LocalDate today = TimeRules.displayDate(clock.instant());
    Lookup lookup = lookup(officeId, data.mapping().getSourceSystem(), rows, recovery);
    List<NormalizedRow> linked = new ArrayList<>(rows.size());
    for (NormalizedRow row : rows) {
      linked.add(row.hasError() ? row : link(row, lookup, today));
    }
    return withExisting(officeId, linked);
  }

  static String duplicateKey(long propertyId, Object signedDate, Object dealType, Object buyer) {
    return propertyId + "|" + signedDate + "|" + dealType + "|" + compact(buyer);
  }

  static String duplicateKey(NormalizedRow row) {
    Map<String, Object> values = row.values();
    return duplicateKey(
        row.contract().propertyId(),
        values.get(ImportTargetFields.CONTRACT_SIGNED_DATE),
        values.get(ImportTargetFields.CONTRACT_DEAL_TYPE),
        values.get(ImportTargetFields.CONTRACT_BUYER_NAME));
  }

  private static String duplicateKey(ContractImportService.Existing contract) {
    return duplicateKey(
        contract.propertyId(), contract.signedDate(), contract.dealType(), contract.buyerName());
  }

  Optional<Long> lockSameContract(long officeId, NormalizedRow row) {
    String key = duplicateKey(row);
    return contractImportService.lockExisting(officeId, row.contract().propertyId()).stream()
        .filter(contract -> key.equals(duplicateKey(contract)))
        .map(ContractImportService.Existing::contractId)
        .findFirst();
  }

  private Lookup lookup(
      long officeId, String sourceSystem, List<NormalizedRow> rows, boolean recovery) {
    Set<String> propertyIds = new LinkedHashSet<>();
    Set<AddressKey> addressKeys = new LinkedHashSet<>();
    Set<String> customerIds = new LinkedHashSet<>();
    Set<ContactKey> contactKeys = new LinkedHashSet<>();
    for (NormalizedRow row : rows) {
      if (row.hasError()) {
        continue;
      }
      add(propertyIds, row, ImportTargetFields.CONTRACT_PROPERTY_SOURCE_ID);
      add(customerIds, row, ImportTargetFields.CONTRACT_SELLER_SOURCE_ID);
      add(customerIds, row, ImportTargetFields.CONTRACT_BUYER_SOURCE_ID);
      if (recovery) continue;
      AddressKey address = address(row);
      if (address != null) {
        addressKeys.add(address);
      }
      for (ContactKey contact : new ContactKey[] {seller(row), buyer(row)}) {
        if (contact != null) {
          contactKeys.add(contact);
        }
      }
    }
    Map<String, Long> properties = new HashMap<>();
    for (List<String> chunk : chunks(propertyIds)) {
      properties.putAll(linkRepository.findActiveProperties(officeId, sourceSystem, chunk));
    }
    Map<AddressKey, List<Long>> addresses = new HashMap<>();
    for (List<AddressKey> chunk : chunks(addressKeys)) {
      addresses.putAll(propertyImportService.findByAddress(officeId, chunk));
    }
    Map<String, Long> customers = new HashMap<>();
    for (List<String> chunk : chunks(customerIds)) {
      customers.putAll(linkRepository.findActiveCustomers(officeId, sourceSystem, chunk));
    }
    Map<ContactKey, Set<Long>> contacts = new HashMap<>();
    for (List<ContactKey> chunk : chunks(contactKeys)) {
      Set<String> names = new HashSet<>();
      chunk.forEach(key -> names.add(key.normalizedName()));
      for (CustomerImportService.ExistingMatch match :
          customerImportService.findExistingMatches(officeId, names, chunk)) {
        if (match.archived()) {
          continue;
        }
        for (String phone : List.of(match.phoneDigits(), match.secondaryPhoneDigits())) {
          contacts
              .computeIfAbsent(
                  new ContactKey(match.normalizedName(), phone), key -> new HashSet<>())
              .add(match.customerId());
        }
      }
    }
    return new Lookup(properties, addresses, customers, contacts, recovery);
  }

  private static NormalizedRow link(NormalizedRow row, Lookup lookup, LocalDate today) {
    List<RowWarning> added = new ArrayList<>();
    LocalDate signed = date(row, ImportTargetFields.CONTRACT_SIGNED_DATE);
    if (signed != null && signed.isAfter(today)) {
      added.add(
          issue(
              "OUT_OF_RANGE",
              ImportTargetFields.CONTRACT_SIGNED_DATE,
              "체결일은 오늘보다 늦을 수 없습니다.",
              Severity.ERROR));
    }
    Long propertyId = property(row, lookup, added);
    Long seller =
        customer(
            row,
            lookup,
            ImportTargetFields.CONTRACT_SELLER_SOURCE_ID,
            ImportTargetFields.CONTRACT_SELLER_NAME,
            ContractImportLinker::seller,
            added);
    Long buyer =
        customer(
            row,
            lookup,
            ImportTargetFields.CONTRACT_BUYER_SOURCE_ID,
            ImportTargetFields.CONTRACT_BUYER_NAME,
            ContractImportLinker::buyer,
            added);
    return row.withContract(
        new ContractImportLink(propertyId, seller, buyer, endedOn(row, today, added), null), added);
  }

  private static Long property(NormalizedRow row, Lookup lookup, List<RowWarning> added) {
    Object sourceId = row.values().get(ImportTargetFields.CONTRACT_PROPERTY_SOURCE_ID);
    if (sourceId != null && lookup.properties().containsKey(sourceId.toString())) {
      return lookup.properties().get(sourceId.toString());
    }
    if (lookup.recovery()) {
      added.add(
          issue(
              "PROPERTY_SOURCE_UNRESOLVED",
              ImportTargetFields.CONTRACT_PROPERTY_SOURCE_ID,
              "같은 출처의 원본 매물 번호를 찾지 못했습니다. 매물을 먼저 가져온 뒤 다시 처리해 주세요.",
              Severity.ERROR));
      return null;
    }
    AddressKey key = address(row);
    List<Long> found = key == null ? List.of() : lookup.addresses().getOrDefault(key, List.of());
    if (found.size() == 1) {
      return found.get(0);
    }
    String field =
        key == null
            ? ImportTargetFields.CONTRACT_PROPERTY_SOURCE_ID
            : ImportTargetFields.CONTRACT_PROPERTY_ADDRESS;
    added.add(
        found.isEmpty()
            ? issue("PROPERTY_NOT_FOUND", field, "이 계약과 이을 매물을 찾지 못했습니다.", Severity.ERROR)
            : issue(
                "PROPERTY_AMBIGUOUS", field, "주소가 같은 매물이 둘 이상이라 하나로 정할 수 없습니다.", Severity.ERROR));
    return null;
  }

  private static Long customer(
      NormalizedRow row,
      Lookup lookup,
      String sourceIdField,
      String nameField,
      Function<NormalizedRow, ContactKey> contact,
      List<RowWarning> added) {
    Object sourceId = row.values().get(sourceIdField);
    if (sourceId != null && lookup.customers().containsKey(sourceId.toString())) {
      return lookup.customers().get(sourceId.toString());
    }
    if (lookup.recovery()) {
      added.add(
          sourceId == null
              ? issue(
                  CUSTOMER_NOT_LINKED,
                  sourceIdField,
                  "원본 고객 번호가 없어 고객과 연결하지 않습니다. 당사자 이름과 연락처만 저장합니다.",
                  Severity.WARNING)
              : issue(
                  "CUSTOMER_SOURCE_UNRESOLVED",
                  sourceIdField,
                  "같은 출처의 원본 고객 번호를 찾지 못했습니다. 고객을 먼저 가져온 뒤 다시 처리해 주세요.",
                  Severity.ERROR));
      return null;
    }
    ContactKey key = contact.apply(row);
    Set<Long> found = key == null ? Set.of() : lookup.contacts().getOrDefault(key, Set.of());
    if (found.size() == 1) {
      return found.iterator().next();
    }
    added.add(
        sourceId == null && key == null
            ? issue(
                CUSTOMER_NOT_LINKED,
                nameField,
                "원본 고객 번호와 연락처가 없어 고객과 이을 수 없습니다. 이름만 저장합니다.",
                Severity.WARNING)
            : issue(
                CUSTOMER_LINK_REQUIRED,
                sourceId == null ? nameField : sourceIdField,
                found.isEmpty()
                    ? "등록된 고객을 찾지 못했습니다. 계약은 저장하고 '고객 연결 필요'로 남깁니다."
                    : "이름과 연락처가 같은 고객이 둘 이상입니다. 계약은 저장하고 '고객 연결 필요'로 남깁니다.",
                Severity.WARNING));
    return null;
  }

  static PartySide sideOf(RowWarning issue) {
    return ImportTargetFields.CONTRACT_SELLER_SOURCE_ID.equals(issue.field())
            || ImportTargetFields.CONTRACT_SELLER_NAME.equals(issue.field())
        ? PartySide.SELLER_LANDLORD
        : PartySide.BUYER_TENANT;
  }

  static List<ContractImportService.PartyCustomer> parties(NormalizedRow row) {
    return List.of(
        new ContractImportService.PartyCustomer(
            PartySide.SELLER_LANDLORD,
            (String) row.values().get(ImportTargetFields.CONTRACT_SELLER_NAME),
            row.contract().sellerCustomerId()),
        new ContractImportService.PartyCustomer(
            PartySide.BUYER_TENANT,
            (String) row.values().get(ImportTargetFields.CONTRACT_BUYER_NAME),
            row.contract().buyerCustomerId()));
  }

  private static LocalDate endedOn(NormalizedRow row, LocalDate today, List<RowWarning> added) {
    Object ended = row.values().get(ImportTargetFields.CONTRACT_ENDED);
    LocalDate stated = date(row, ImportTargetFields.CONTRACT_ENDED_DATE);
    if (Boolean.FALSE.equals(ended)) {
      if (stated != null) {
        added.add(
            issue(
                "CONTRACT_VALUE_MISMATCH",
                ImportTargetFields.CONTRACT_ENDED_DATE,
                "계속되는 계약에는 실제 종료일을 넣을 수 없습니다.",
                Severity.ERROR));
      }
      return null;
    }
    LocalDate signed = date(row, ImportTargetFields.CONTRACT_SIGNED_DATE);
    if (stated != null) {
      if (!between(signed, stated, today)) {
        added.add(
            issue(
                "OUT_OF_RANGE",
                ImportTargetFields.CONTRACT_ENDED_DATE,
                "실제 종료일은 체결일과 오늘 사이여야 합니다.",
                Severity.ERROR));
      }
      return stated;
    }
    if (Boolean.TRUE.equals(ended)) {
      added.add(
          issue(
              "CONTRACT_END_DATE_REQUIRED",
              ImportTargetFields.CONTRACT_ENDED_DATE,
              "끝난 계약인데 실제로 언제 끝났는지 적혀 있지 않습니다.",
              Severity.ERROR));
      return null;
    }
    boolean unreadable =
        row.warnings().stream()
            .anyMatch(warning -> ImportTargetFields.CONTRACT_ENDED.equals(warning.field()));
    LocalDate last = termEnd(row);
    if (unreadable || (last != null && last.isBefore(today))) {
      added.add(
          issue(
              "CONTRACT_END_UNCLEAR",
              ImportTargetFields.CONTRACT_ENDED,
              unreadable ? "끝난 계약인지 읽을 수 없습니다." : "날짜는 지났는데 끝난 계약인지 적혀 있지 않습니다.",
              Severity.ERROR));
    }
    return null;
  }

  static Optional<LocalDate> usableTermEnd(NormalizedRow row, LocalDate today) {
    if (Boolean.FALSE.equals(row.values().get(ImportTargetFields.CONTRACT_ENDED))
        || row.values().get(ImportTargetFields.CONTRACT_ENDED_DATE) != null) {
      return Optional.empty();
    }
    LocalDate signed = date(row, ImportTargetFields.CONTRACT_SIGNED_DATE);
    return Optional.ofNullable(termEnd(row)).filter(last -> between(signed, last, today));
  }

  private static LocalDate termEnd(NormalizedRow row) {
    return date(
        row,
        "SALE".equals(row.values().get(ImportTargetFields.CONTRACT_DEAL_TYPE))
            ? ImportTargetFields.CONTRACT_BALANCE_DUE_DATE
            : ImportTargetFields.CONTRACT_LEASE_END);
  }

  private static boolean between(LocalDate signed, LocalDate day, LocalDate today) {
    return !day.isAfter(today) && (signed == null || !day.isBefore(signed));
  }

  private List<NormalizedRow> withExisting(long officeId, List<NormalizedRow> rows) {
    Set<Long> propertyIds = new LinkedHashSet<>();
    for (NormalizedRow row : rows) {
      if (!row.hasError()) {
        propertyIds.add(row.contract().propertyId());
      }
    }
    Map<String, Long> existing = new HashMap<>();
    for (ContractImportService.Existing contract :
        contractImportService.findExisting(officeId, propertyIds)) {
      existing.putIfAbsent(duplicateKey(contract), contract.contractId());
    }
    if (existing.isEmpty()) {
      return rows;
    }
    return rows.stream()
        .map(
            row -> {
              Long found = row.hasError() ? null : existing.get(duplicateKey(row));
              return found == null
                  ? row
                  : row.withContract(row.contract().withExisting(found), List.of());
            })
        .toList();
  }

  private static AddressKey address(NormalizedRow row) {
    String address = compact(row.values().get(ImportTargetFields.CONTRACT_PROPERTY_ADDRESS));
    return address.isEmpty()
        ? null
        : new AddressKey(
            address,
            compact(row.values().get(ImportTargetFields.CONTRACT_PROPERTY_ADDRESS_DETAIL)));
  }

  private static ContactKey seller(NormalizedRow row) {
    return contact(
        row, ImportTargetFields.CONTRACT_SELLER_NAME, ImportTargetFields.CONTRACT_SELLER_PHONE);
  }

  private static ContactKey buyer(NormalizedRow row) {
    return contact(
        row, ImportTargetFields.CONTRACT_BUYER_NAME, ImportTargetFields.CONTRACT_BUYER_PHONE);
  }

  private static ContactKey contact(NormalizedRow row, String nameField, String phoneField) {
    String name = compact(row.values().get(nameField));
    Object phone = row.values().get(phoneField);
    String digits = phone == null ? "" : NON_DIGIT.matcher(phone.toString()).replaceAll("");
    return name.isEmpty() || digits.isEmpty() ? null : new ContactKey(name, digits);
  }

  private static void add(Set<String> ids, NormalizedRow row, String field) {
    if (row.values().get(field) instanceof String id) {
      ids.add(id);
    }
  }

  private static LocalDate date(NormalizedRow row, String field) {
    return row.values().get(field) instanceof LocalDate date ? date : null;
  }

  private static String compact(Object value) {
    return value == null ? "" : WHITESPACE.matcher(value.toString()).replaceAll("").toLowerCase();
  }

  private static RowWarning issue(String code, String field, String message, Severity severity) {
    return new RowWarning(code, field, message, severity);
  }

  private static <T> List<List<T>> chunks(Collection<T> items) {
    List<T> all = new ArrayList<>(items);
    List<List<T>> result = new ArrayList<>();
    for (int start = 0; start < all.size(); start += CHUNK) {
      result.add(all.subList(start, Math.min(start + CHUNK, all.size())));
    }
    return result;
  }
}
