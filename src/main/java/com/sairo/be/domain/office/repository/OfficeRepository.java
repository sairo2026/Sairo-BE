package com.sairo.be.domain.office.repository;

import com.sairo.be.domain.office.entity.Office;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OfficeRepository extends JpaRepository<Office, Long> {

  Optional<Office> findByRegistrationAuthorityAndRealEstateLicenseNumber(
      String registrationAuthority, String realEstateLicenseNumber);

  @Query(
      nativeQuery = true,
      value =
          """
          SELECT o.id FROM office o
           WHERE o.registration_authority = :authority
             AND regexp_replace(translate(normalize(o.real_estate_license_number, NFKC),
                                          :dashes, :hyphens), :ignored, '', 'g') = :licenseKey
           ORDER BY o.id
           LIMIT 1
          """)
  Optional<Long> findIdByLicenseKey(
      @Param("authority") String authority,
      @Param("licenseKey") String licenseKey,
      @Param("dashes") String dashes,
      @Param("hyphens") String hyphens,
      @Param("ignored") String ignored);

  boolean existsByBusinessRegistrationNumber(String businessRegistrationNumber);
}
