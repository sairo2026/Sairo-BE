package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.customer.repository.CustomerImportRepository;
import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.migration.entity.ImportRecordLink;
import com.sairo.be.domain.migration.entity.ImportSkipReason;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportRecordLinkRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportDuplicateClassifier {

  private static final int LOOKUP_CHUNK = 500;
  private static final int CUSTOMER_CONTACT_LOOKUP_CHUNK = 2_000;
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");
  private static final Pattern NON_DIGIT = Pattern.compile("\\D");

  public record Judgement(ImportSkipReason reason, Long matchedEntityId, boolean matchedArchived) {

    static final Judgement NEW = new Judgement(null, null, false);

    public boolean skipped() {
      return reason != null;
    }
  }

  private record ExistingCustomer(long customerId, boolean archived) {}

  private final ImportRecordLinkRepository linkRepository;
  private final CustomerImportService customerImportService;

  public ImportDuplicateClassifier(
      ImportRecordLinkRepository linkRepository, CustomerImportService customerImportService) {
    this.linkRepository = linkRepository;
    this.customerImportService = customerImportService;
  }

  public Session open(
      Long officeId, ImportTargetType type, String sourceSystem, List<NormalizedRow> rows) {
    return open(officeId, type, sourceSystem, rows, false);
  }

  Session open(
      Long officeId,
      ImportTargetType type,
      String sourceSystem,
      List<NormalizedRow> rows,
      boolean scanOffice) {
    int linkChunk = scanOffice ? CUSTOMER_CONTACT_LOOKUP_CHUNK : LOOKUP_CHUNK;
    Map<String, Long> linked = loadLinked(officeId, type, sourceSystem, rows, linkChunk);
    Map<String, ExistingCustomer> existing =
        type == ImportTargetType.CUSTOMER
            ? loadExistingCustomers(officeId, rows, scanOffice)
            : Map.of();
    return new Session(type, linked, existing);
  }

  private static String customerKey(String name, String phoneDigits) {
    return name + "|" + phoneDigits;
  }

  private static String compact(Object value) {
    return value == null ? "" : WHITESPACE.matcher(value.toString()).replaceAll("").toLowerCase();
  }

  private static String digits(Object value) {
    return value == null ? "" : NON_DIGIT.matcher(value.toString()).replaceAll("");
  }

  private static Set<String> customerKeys(NormalizedRow row) {
    Set<String> keys = new LinkedHashSet<>();
    for (CustomerImportRepository.ContactKey key : contactKeys(row)) {
      keys.add(customerKey(key.normalizedName(), key.phoneDigits()));
    }
    return keys;
  }

  static List<CustomerImportRepository.ContactKey> contactKeys(NormalizedRow row) {
    String name = compact(row.values().get(ImportTargetFields.CUSTOMER_NAME));
    if (name.isEmpty()) {
      return List.of();
    }
    return List.of(ImportTargetFields.CUSTOMER_PHONE, ImportTargetFields.CUSTOMER_SECONDARY_PHONE)
        .stream()
        .map(field -> digits(row.values().get(field)))
        .filter(phone -> !phone.isEmpty())
        .distinct()
        .map(phone -> new CustomerImportRepository.ContactKey(name, phone))
        .toList();
  }

  private Map<String, Long> loadLinked(
      Long officeId,
      ImportTargetType type,
      String sourceSystem,
      List<NormalizedRow> rows,
      int linkChunk) {
    Set<String> ids = new LinkedHashSet<>();
    for (NormalizedRow row : rows) {
      if (row.sourceId() != null) {
        ids.add(row.sourceId());
      }
    }
    Map<String, Long> linked = new HashMap<>();
    List<String> idList = new ArrayList<>(ids);
    for (int start = 0; start < idList.size(); start += linkChunk) {
      List<String> chunk = idList.subList(start, Math.min(start + linkChunk, idList.size()));
      for (ImportRecordLink link :
          linkRepository.findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
              officeId, sourceSystem, type, chunk)) {
        linked.put(link.getSourceId(), link.getTargetEntityId());
      }
    }
    return linked;
  }

  private Map<String, ExistingCustomer> loadExistingCustomers(
      Long officeId, List<NormalizedRow> rows, boolean scanOffice) {
    Map<String, List<CustomerImportRepository.ContactKey>> keysByName = new LinkedHashMap<>();
    for (NormalizedRow row : rows) {
      if (row.hasError()) {
        continue;
      }
      String name = compact(row.values().get(ImportTargetFields.CUSTOMER_NAME));
      for (String field :
          List.of(ImportTargetFields.CUSTOMER_PHONE, ImportTargetFields.CUSTOMER_SECONDARY_PHONE)) {
        String phone = digits(row.values().get(field));
        if (!name.isEmpty() && !phone.isEmpty()) {
          keysByName
              .computeIfAbsent(name, key -> new ArrayList<>())
              .add(new CustomerImportRepository.ContactKey(name, phone));
        }
      }
    }
    Map<String, ExistingCustomer> existing = new HashMap<>();
    List<String> nameList = new ArrayList<>(keysByName.keySet());
    int chunkSize = scanOffice ? nameList.size() : CUSTOMER_CONTACT_LOOKUP_CHUNK;
    for (int start = 0; start < nameList.size(); start += chunkSize) {
      List<String> chunk = nameList.subList(start, Math.min(start + chunkSize, nameList.size()));
      Set<CustomerImportRepository.ContactKey> keys = new LinkedHashSet<>();
      for (String name : chunk) {
        keys.addAll(keysByName.get(name));
      }
      List<CustomerImportService.ExistingMatch> matches =
          scanOffice
              ? customerImportService.findExistingMatches(officeId, chunk, keys, true)
              : customerImportService.findExistingMatches(officeId, chunk, keys);
      for (CustomerImportService.ExistingMatch match : matches) {
        for (String phone : List.of(match.phoneDigits(), match.secondaryPhoneDigits())) {
          if (!phone.isEmpty()) {
            existing.putIfAbsent(
                customerKey(match.normalizedName(), phone),
                new ExistingCustomer(match.customerId(), match.archived()));
          }
        }
      }
    }
    return existing;
  }

  public static final class Session {

    private final ImportTargetType type;
    private final Map<String, Long> linked;
    private final Map<String, ExistingCustomer> existing;
    private final Set<String> createdIds = new HashSet<>();
    private final Set<String> createdKeys = new HashSet<>();

    private Session(
        ImportTargetType type, Map<String, Long> linked, Map<String, ExistingCustomer> existing) {
      this.type = type;
      this.linked = linked;
      this.existing = existing;
    }

    public Judgement judge(NormalizedRow row) {
      if (row.hasError()) {
        return Judgement.NEW;
      }
      String id = row.sourceId();
      if (id != null && linked.containsKey(id)) {
        return new Judgement(ImportSkipReason.ALREADY_IMPORTED, linked.get(id), false);
      }
      if (id != null && createdIds.contains(id)) {
        return new Judgement(ImportSkipReason.DUPLICATE_IN_FILE, null, false);
      }
      if (type == ImportTargetType.CONTRACT && row.contract() != null) {
        Long matched = row.contract().existingContractId();
        if (matched != null) {
          return new Judgement(ImportSkipReason.DUPLICATE_EXISTING, matched, false);
        }
        if (createdKeys.contains(ContractImportLinker.duplicateKey(row))) {
          return new Judgement(ImportSkipReason.DUPLICATE_IN_FILE, null, false);
        }
      }
      if (type == ImportTargetType.CUSTOMER) {
        Set<String> keys = customerKeys(row);
        for (String key : keys) {
          ExistingCustomer match = existing.get(key);
          if (match != null) {
            return new Judgement(
                ImportSkipReason.DUPLICATE_EXISTING, match.customerId(), match.archived());
          }
        }
        for (String key : keys) {
          if (createdKeys.contains(key)) {
            return new Judgement(ImportSkipReason.DUPLICATE_IN_FILE, null, false);
          }
        }
      }
      return Judgement.NEW;
    }

    boolean allNewCustomers(List<NormalizedRow> rows) {
      if (type != ImportTargetType.CUSTOMER) return false;
      Set<String> ids = new HashSet<>();
      Set<String> contacts = new HashSet<>();
      for (NormalizedRow row : rows) {
        if (row.hasError()
            || row.sourceId() == null
            || !ids.add(row.sourceId())
            || judge(row).skipped()) {
          return false;
        }
        for (String key : customerKeys(row)) {
          if (!contacts.add(key)) return false;
        }
      }
      return true;
    }

    public void markCreated(NormalizedRow row) {
      if (row.sourceId() != null) {
        createdIds.add(row.sourceId());
      }
      if (type == ImportTargetType.CUSTOMER) {
        createdKeys.addAll(customerKeys(row));
      }
      if (type == ImportTargetType.CONTRACT && row.contract() != null) {
        createdKeys.add(ContractImportLinker.duplicateKey(row));
      }
    }
  }
}
