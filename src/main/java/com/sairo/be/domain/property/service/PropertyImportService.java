package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.PropertyArchiveRepository;
import com.sairo.be.domain.property.repository.PropertyImportRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.ImportedRecordState;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class PropertyImportService {

  public record MatchCandidate(
      long propertyId, String normalizedAddress, String normalizedAddressDetail) {}

  public record AddressKey(String address, String detail) {}

  private final PropertyCommandService commandService;
  private final PropertyImportRepository importRepository;
  private final PropertyArchiveRepository archiveRepository;

  public PropertyImportService(
      PropertyCommandService commandService,
      PropertyImportRepository importRepository,
      PropertyArchiveRepository archiveRepository) {
    this.commandService = commandService;
    this.importRepository = importRepository;
    this.archiveRepository = archiveRepository;
  }

  @Transactional
  public long create(StaffPrincipal principal, ObjectNode body) {
    Long categoryId = importRepository.findDefaultCategoryId(principal.officeId());
    if (categoryId == null) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    body.put("categoryId", categoryId);
    return commandService.createImported(principal, body).propertyId();
  }

  @Transactional(readOnly = true)
  public List<MatchCandidate> findMatchCandidates(
      long officeId, Collection<String> addresses, int perAddressLimit) {
    return importRepository.findMatchCandidates(officeId, addresses, perAddressLimit).stream()
        .map(
            row ->
                new MatchCandidate(
                    row.propertyId(), row.normalizedAddress(), row.normalizedAddressDetail()))
        .toList();
  }

  @Transactional(readOnly = true)
  public Map<AddressKey, List<Long>> findByAddress(long officeId, Collection<AddressKey> keys) {
    Map<AddressKey, List<Long>> found = new HashMap<>();
    importRepository
        .findByAddress(
            officeId,
            keys.stream().map(AddressKey::address).toList(),
            keys.stream().map(AddressKey::detail).toList())
        .forEach(
            row ->
                found
                    .computeIfAbsent(
                        new AddressKey(row.addressKey(), row.detailKey()), key -> new ArrayList<>())
                    .add(row.propertyId()));
    return found;
  }

  @Transactional
  public ImportedRecordState inspect(long officeId, long propertyId) {
    return importRepository.inspect(officeId, propertyId);
  }

  @Transactional
  public void remove(long propertyId) {
    archiveRepository.deleteDraftRows(propertyId);
  }
}
