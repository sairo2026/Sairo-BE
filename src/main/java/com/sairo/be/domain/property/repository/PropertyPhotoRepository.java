package com.sairo.be.domain.property.repository;

import com.sairo.be.domain.property.entity.PropertyPhoto;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PropertyPhotoRepository extends JpaRepository<PropertyPhoto, Long> {

  List<PropertyPhoto> findByPropertyIdOrderBySortOrderAscIdAsc(Long propertyId);

  Optional<PropertyPhoto> findByIdAndPropertyId(Long id, Long propertyId);

  long countByPropertyId(Long propertyId);

  @Query(
      value =
          """
          SELECT m.id
          FROM office_membership m JOIN app_user u ON u.id = m.user_id
          WHERE m.id = :membershipId AND m.user_id = :userId AND m.office_id = :officeId
            AND m.status = 'APPROVED' AND m.role = :staffRole AND u.account_status = 'ACTIVE'
          FOR SHARE
          """,
      nativeQuery = true)
  Optional<Long> lockApprovedUploader(
      @Param("membershipId") Long membershipId,
      @Param("userId") Long userId,
      @Param("officeId") Long officeId,
      @Param("staffRole") String staffRole);

  @Query(
      "select coalesce(max(p.sortOrder), 0) from PropertyPhoto p where p.propertyId = :propertyId")
  int findMaxSortOrder(@Param("propertyId") Long propertyId);
}
