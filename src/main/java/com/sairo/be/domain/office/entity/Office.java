package com.sairo.be.domain.office.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "office")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Office {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 100)
  private String name;

  @Enumerated(EnumType.STRING)
  @Column(name = "entity_type", nullable = false, length = 12)
  private OfficeEntityType entityType;

  @Column(name = "internal_test_id", updatable = false)
  private UUID internalTestId;

  @Column(name = "registration_authority", length = 100)
  private String registrationAuthority;

  @Column(name = "real_estate_license_number", length = 30)
  private String realEstateLicenseNumber;

  @Column(name = "business_registration_number", length = 10)
  private String businessRegistrationNumber;

  @Column(name = "representative_name", length = 50)
  private String representativeName;

  @Column(name = "representative_phone", length = 30)
  private String representativePhone;

  @Column(name = "business_contact_phone", length = 30)
  private String businessContactPhone;

  @Column(length = 300)
  private String address;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Version
  @Column(nullable = false)
  private Long version = 1L;

  public static Office register(
      String name,
      OfficeEntityType entityType,
      String registrationAuthority,
      String realEstateLicenseNumber,
      String businessRegistrationNumber,
      String representativeName,
      String representativePhone,
      String address) {
    Office office = new Office();
    office.name = name;
    office.entityType = entityType;
    office.registrationAuthority = registrationAuthority;
    office.realEstateLicenseNumber = realEstateLicenseNumber;
    office.businessRegistrationNumber = businessRegistrationNumber;
    office.representativeName = representativeName;
    office.representativePhone = representativePhone;
    office.address = address;
    return office;
  }

  public static Office registerInternalTest(String name) {
    Office office = new Office();
    office.name = name;
    office.entityType = OfficeEntityType.INDIVIDUAL;
    office.internalTestId = UUID.randomUUID();
    return office;
  }

  public void changeRepresentativePhone(String representativePhone) {
    this.representativePhone = representativePhone;
  }

  public void changeBusinessContactPhone(String businessContactPhone) {
    this.businessContactPhone = businessContactPhone;
  }

  public void changeAddress(String address) {
    this.address = address;
  }

  public void changeRegistrationInfo(
      OfficeEntityType entityType,
      String registrationAuthority,
      String realEstateLicenseNumber,
      String businessRegistrationNumber) {
    this.entityType = entityType;
    this.registrationAuthority = registrationAuthority;
    this.realEstateLicenseNumber = realEstateLicenseNumber;
    this.businessRegistrationNumber = businessRegistrationNumber;
  }

  public void changeRepresentative(String representativeName, String representativePhone) {
    this.representativeName = representativeName;
    this.representativePhone = representativePhone;
  }

  @PrePersist
  void onCreate() {
    Instant now = Instant.now();
    createdAt = now;
    updatedAt = now;
  }

  @PreUpdate
  void onUpdate() {
    updatedAt = Instant.now();
  }
}
