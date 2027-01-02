package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.entity.DealType;
import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.repository.PropertyArchiveRepository;
import com.sairo.be.domain.property.repository.PropertyImportRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.ImportedRecordState;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

  public record ImportedOffer(
      String dealType, Long salePrice, Long depositAmount, Long monthlyRentAmount) {}

  private final PropertyCommandService commandService;
  private final PropertyImportRepository importRepository;
  private final PropertyArchiveRepository archiveRepository;
  private final PropertyOfferService offerService;
  private final PropertyGuard guard;
  private final OfficeMembershipLock officeLock;
  private final WorkEditService edits;

  public PropertyImportService(
      PropertyCommandService commandService,
      PropertyImportRepository importRepository,
      PropertyArchiveRepository archiveRepository,
      PropertyOfferService offerService,
      PropertyGuard guard,
      OfficeMembershipLock officeLock,
      WorkEditService edits) {
    this.commandService = commandService;
    this.importRepository = importRepository;
    this.archiveRepository = archiveRepository;
    this.offerService = offerService;
    this.guard = guard;
    this.officeLock = officeLock;
    this.edits = edits;
  }

  @Transactional
  public long create(
      StaffPrincipal principal, ObjectNode body, Long namedManagerId, ImportedOffer offer) {
    if (namedManagerId != null) {
      officeLock.lockShared(principal.officeId());
      guard.validateManagingMember(principal.officeId(), namedManagerId);
      body.put("managingMembershipId", namedManagerId);
    }
    long propertyId = create(principal, body);
    if (offer != null) {
      offerService.openImported(
          propertyId,
          DealType.valueOf(offer.dealType()),
          offer.salePrice(),
          offer.depositAmount(),
          offer.monthlyRentAmount());
    }
    return propertyId;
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
  public ImportedRecordState inspect(long officeId, long propertyId, Long importedOfferId) {
    return importRepository.inspect(officeId, propertyId, importedOfferId);
  }

  @Transactional
  public PropertyCommandService.Activation undoActivation(
      StaffPrincipal principal,
      long propertyId,
      long version,
      Long activatedVersion,
      boolean untouched,
      List<String> filled,
      String previousAddress,
      boolean confirm) {
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    guard.requireNotArchived(property);
    Long current = property.getVersion();
    String blocked = null;
    if (!property.isActive()) {
      blocked = "ALREADY_DRAFT";
    } else if (!edits.canUndoActivation(
        principal,
        propertyId,
        property.getManagingMembershipId(),
        filled.contains("managingMembershipId"))) {
      blocked = "EDIT_NOT_ALLOWED";
    } else if (activatedVersion == null) {
      blocked = "NOT_ACTIVATED_HERE";
    } else if (current != version) {
      blocked = "VERSION_CONFLICT";
    } else if (!current.equals(activatedVersion) || !untouched) {
      blocked = "FOLLOW_UP_EDIT";
    } else if (archiveRepository.hasReferences(principal.officeId(), propertyId)) {
      blocked = "IN_USE";
    }
    if (blocked != null || !confirm) {
      return new PropertyCommandService.Activation(blocked == null ? "READY" : blocked, current);
    }
    return commandService.undoImportedActivation(principal, property, filled, previousAddress);
  }

  @Transactional(readOnly = true)
  public Set<Long> referenced(long officeId, Collection<Long> propertyIds) {
    return archiveRepository.findReferenced(officeId, propertyIds);
  }

  @Transactional
  public void remove(long propertyId) {
    archiveRepository.deleteDraftRows(propertyId);
  }
}
