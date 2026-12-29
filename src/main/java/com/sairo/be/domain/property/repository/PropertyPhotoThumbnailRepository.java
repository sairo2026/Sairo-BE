package com.sairo.be.domain.property.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PropertyPhotoThumbnailRepository {

  public record PhotoFile(String objectKey, String thumbnailObjectKey, boolean unavailable) {}

  private final JdbcClient jdbcClient;

  public PropertyPhotoThumbnailRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<PhotoFile> find(long officeId, long propertyId, long photoId) {
    return jdbcClient
        .sql(
            "SELECT ph.object_key, ph.thumbnail_object_key,"
                + " ph.thumbnail_unavailable_at IS NOT NULL AS unavailable"
                + " FROM property_photo ph JOIN property p ON p.id = ph.property_id"
                + " WHERE ph.id = :photoId AND ph.property_id = :propertyId"
                + " AND p.office_id = :officeId")
        .param("photoId", photoId)
        .param("propertyId", propertyId)
        .param("officeId", officeId)
        .query(
            (rs, i) ->
                new PhotoFile(
                    rs.getString("object_key"),
                    rs.getString("thumbnail_object_key"),
                    rs.getBoolean("unavailable")))
        .optional();
  }

  public boolean saveThumbnail(long photoId, String thumbnailObjectKey) {
    return jdbcClient
            .sql(
                "UPDATE property_photo SET thumbnail_object_key = :key"
                    + " WHERE id = :photoId AND thumbnail_object_key IS NULL")
            .param("key", thumbnailObjectKey)
            .param("photoId", photoId)
            .update()
        == 1;
  }

  public void markUnavailable(long photoId, Instant now) {
    jdbcClient
        .sql(
            "UPDATE property_photo SET thumbnail_unavailable_at = :now"
                + " WHERE id = :photoId AND thumbnail_object_key IS NULL"
                + " AND thumbnail_unavailable_at IS NULL")
        .param("now", Timestamp.from(now))
        .param("photoId", photoId)
        .update();
  }

  public List<String> lockObjectKeys(long propertyId) {
    return jdbcClient
        .sql(
            "SELECT object_key, thumbnail_object_key FROM property_photo"
                + " WHERE property_id = :propertyId ORDER BY id FOR UPDATE")
        .param("propertyId", propertyId)
        .query(PropertyPhotoThumbnailRepository::keys)
        .list()
        .stream()
        .flatMap(List::stream)
        .toList();
  }

  public List<String> lockObjectKeys(long propertyId, long photoId) {
    return jdbcClient
        .sql(
            "SELECT object_key, thumbnail_object_key FROM property_photo"
                + " WHERE id = :photoId AND property_id = :propertyId FOR UPDATE")
        .param("photoId", photoId)
        .param("propertyId", propertyId)
        .query(PropertyPhotoThumbnailRepository::keys)
        .optional()
        .orElse(List.of());
  }

  private static List<String> keys(ResultSet rs, int rowNum) throws SQLException {
    return Stream.of(rs.getString("object_key"), rs.getString("thumbnail_object_key"))
        .filter(Objects::nonNull)
        .toList();
  }
}
