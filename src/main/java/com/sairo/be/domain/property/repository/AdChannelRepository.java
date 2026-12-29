package com.sairo.be.domain.property.repository;

import com.sairo.be.domain.property.entity.AdTypes.AdFormat;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class AdChannelRepository {

  private static final String COLUMNS = "SELECT id, name, format, active, version FROM ad_channel";

  public record ContactRow(String registeredPhone, long version) {}

  public record ChannelRow(Long id, String name, AdFormat format, boolean active, long version) {}

  public record MonthRow(
      Long channelId,
      String channelName,
      Integer reportedCount,
      long version,
      long recordedCount,
      long linkedCustomerCount) {}

  private final JdbcClient jdbcClient;

  public AdChannelRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<ContactRow> contact(Long officeId) {
    return jdbcClient
        .sql("SELECT registered_phone, version FROM ad_contact WHERE office_id = :office")
        .param("office", officeId)
        .query((rs, rowNum) -> new ContactRow(rs.getString(1), rs.getLong(2)))
        .optional();
  }

  public void saveContact(Long officeId, String phone, Long membershipId, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO ad_contact AS a (office_id, registered_phone, updated_by_membership_id,"
                + " updated_at) VALUES (:office, :phone, :member, :now) ON CONFLICT (office_id) DO"
                + " UPDATE SET registered_phone = excluded.registered_phone,"
                + " updated_by_membership_id = excluded.updated_by_membership_id,"
                + " updated_at = excluded.updated_at, version = a.version + 1")
        .param("office", officeId)
        .param("phone", phone)
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .update();
  }

  public List<ChannelRow> channels(Long officeId) {
    return jdbcClient
        .sql(COLUMNS + " WHERE office_id = :office ORDER BY id")
        .param("office", officeId)
        .query((rs, rowNum) -> row(rs))
        .list();
  }

  public Optional<ChannelRow> find(Long officeId, Long channelId) {
    return find(officeId, channelId, "");
  }

  public Optional<ChannelRow> lock(Long officeId, Long channelId) {
    return find(officeId, channelId, " FOR UPDATE");
  }

  private Optional<ChannelRow> find(Long officeId, Long channelId, String suffix) {
    return jdbcClient
        .sql(COLUMNS + " WHERE id = :id AND office_id = :office" + suffix)
        .param("id", channelId)
        .param("office", officeId)
        .query((rs, rowNum) -> row(rs))
        .optional();
  }

  public Long insert(Long officeId, String name, AdFormat format, Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO ad_channel (office_id, name, format, created_at, updated_at) VALUES"
                + " (:office, :name, :format, :now, :now) RETURNING id")
        .param("office", officeId)
        .param("name", name)
        .param("format", format.name())
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public void update(Long channelId, String name, AdFormat format, boolean active, Instant now) {
    jdbcClient
        .sql(
            "UPDATE ad_channel SET name = :name, format = :format, active = :active,"
                + " updated_at = :now, version = version + 1 WHERE id = :id")
        .param("id", channelId)
        .param("name", name)
        .param("format", format.name())
        .param("active", active)
        .param("now", Timestamp.from(now))
        .update();
  }

  public Optional<Long> monthVersion(Long channelId, LocalDate month) {
    return jdbcClient
        .sql("SELECT version FROM ad_channel_month WHERE channel_id = :id AND month = :month")
        .param("id", channelId)
        .param("month", month)
        .query(Long.class)
        .optional();
  }

  public void saveMonth(
      Long officeId,
      Long channelId,
      LocalDate month,
      int reportedCount,
      Long membershipId,
      Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO ad_channel_month AS a (channel_id, office_id, month, reported_count,"
                + " updated_by_membership_id, updated_at) VALUES (:id, :office, :month, :count,"
                + " :member, :now) ON CONFLICT (channel_id, month) DO UPDATE SET reported_count ="
                + " excluded.reported_count, updated_by_membership_id ="
                + " excluded.updated_by_membership_id, updated_at = excluded.updated_at,"
                + " version = a.version + 1")
        .param("id", channelId)
        .param("office", officeId)
        .param("month", month)
        .param("count", reportedCount)
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .update();
  }

  public List<MonthRow> reconciliation(Long officeId, LocalDate month) {
    return jdbcClient
        .sql(
            "SELECT c.id, c.name, m.reported_count, coalesce(m.version, 0), count(i.id),"
                + " count(i.customer_id) FROM ad_channel c LEFT JOIN ad_channel_month m ON"
                + " m.channel_id = c.id AND m.month = :month LEFT JOIN ad_inflow i ON i.channel_id"
                + " = c.id AND i.received_on >= :month AND i.received_on < :next WHERE c.office_id"
                + " = :office GROUP BY c.id, c.name, m.reported_count, m.version ORDER BY c.id")
        .param("month", month)
        .param("next", month.plusMonths(1))
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new MonthRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getObject(3, Integer.class),
                    rs.getLong(4),
                    rs.getLong(5),
                    rs.getLong(6)))
        .list();
  }

  private static ChannelRow row(ResultSet rs) throws SQLException {
    return new ChannelRow(
        rs.getLong("id"),
        rs.getString("name"),
        AdFormat.valueOf(rs.getString("format")),
        rs.getBoolean("active"),
        rs.getLong("version"));
  }
}
