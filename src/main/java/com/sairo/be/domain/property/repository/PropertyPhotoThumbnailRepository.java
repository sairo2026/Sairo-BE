package com.sairo.be.domain.property.repository;

import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PropertyPhotoThumbnailRepository {

  private final JdbcClient jdbcClient;

  public PropertyPhotoThumbnailRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<String> findObjectKey(long officeId, long propertyId, long photoId) {
    return jdbcClient
        .sql(
            "SELECT ph.object_key FROM property_photo ph JOIN property p ON p.id = ph.property_id"
                + " WHERE ph.id = :photoId AND ph.property_id = :propertyId"
                + " AND p.office_id = :officeId")
        .param("photoId", photoId)
        .param("propertyId", propertyId)
        .param("officeId", officeId)
        .query(String.class)
        .optional();
  }
}
