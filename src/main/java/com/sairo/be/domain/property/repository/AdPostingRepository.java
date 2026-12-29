package com.sairo.be.domain.property.repository;

import com.sairo.be.domain.property.dto.response.AdResponses.AdContentView;
import com.sairo.be.domain.property.entity.AdTypes.AdAttention;
import com.sairo.be.domain.property.entity.AdTypes.AdEventAction;
import com.sairo.be.domain.property.entity.AdTypes.AdState;
import com.sairo.be.domain.property.entity.AdTypes.AdWithdrawReason;
import com.sairo.be.domain.property.entity.DealType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Repository
public class AdPostingRepository {

  private static final String LIVE = "a.state IN ('READY', 'POSTED')";
  private static final String SELECT =
      "SELECT a.*, p.name AS property_name, c.name AS channel_name FROM ad_posting a JOIN property"
          + " p ON p.id = a.property_id JOIN ad_channel c ON c.id = a.channel_id";

  public record PostingRow(
      Long id,
      Long officeId,
      Long channelId,
      String channelName,
      Long propertyId,
      String propertyName,
      DealType dealType,
      AdState state,
      AdAttention attention,
      List<String> attentionReasons,
      AdContentView confirmedContent,
      Long confirmedByMembershipId,
      Instant confirmedAt,
      AdContentView exportedContent,
      Instant exportedAt,
      AdContentView liveContent,
      Instant postedAt,
      String externalUrl,
      String externalRef,
      Instant withdrawnAt,
      AdWithdrawReason withdrawReason,
      Long taskId,
      Long taskMembershipId,
      long version) {}

  public record PostingFilter(
      Long officeId,
      Long propertyId,
      Long channelId,
      AdState state,
      AdAttention attention,
      Long beforeId) {}

  public record EventRow(String action, Long membershipId, Instant createdAt) {}

  public record InflowRow(
      Long id, LocalDate receivedOn, Long customerId, Long recordedByMembershipId) {}

  public record PropertyKey(Long officeId, Long propertyId) {}

  private final JdbcClient jdbcClient;
  private final ObjectMapper objectMapper;

  public AdPostingRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
    this.jdbcClient = jdbcClient;
    this.objectMapper = objectMapper;
  }

  public Optional<PostingRow> find(Long officeId, Long postingId) {
    return jdbcClient
        .sql(SELECT + " WHERE a.id = :id AND a.office_id = :office")
        .param("id", postingId)
        .param("office", officeId)
        .query((rs, rowNum) -> row(rs))
        .optional();
  }

  public List<PostingRow> lockLive(Long propertyId) {
    return jdbcClient
        .sql(SELECT + " WHERE a.property_id = :id AND " + LIVE + " ORDER BY a.id FOR UPDATE OF a")
        .param("id", propertyId)
        .query((rs, rowNum) -> row(rs))
        .list();
  }

  public boolean hasLive(Long propertyId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM ad_posting a WHERE a.property_id = :id AND " + LIVE + ")")
        .param("id", propertyId)
        .query(Boolean.class)
        .single();
  }

  public Optional<Long> findLive(Long channelId, Long propertyId, DealType dealType) {
    return jdbcClient
        .sql(
            "SELECT a.id FROM ad_posting a WHERE a.channel_id = :channel AND a.property_id ="
                + " :property AND a.deal_type = :deal AND "
                + LIVE)
        .param("channel", channelId)
        .param("property", propertyId)
        .param("deal", dealType.name())
        .query(Long.class)
        .optional();
  }

  public boolean sameAddressLive(
      Long officeId, Long channelId, Long propertyId, DealType dealType) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM property me JOIN property p ON p.office_id ="
                + " me.office_id AND p.id <> me.id AND lower(regexp_replace(coalesce(p.address,"
                + " ''), '\\s+', '', 'g')) = lower(regexp_replace(me.address, '\\s+', '', 'g')) AND"
                + " lower(regexp_replace(coalesce(p.address_detail, ''), '\\s+', '', 'g')) ="
                + " lower(regexp_replace(coalesce(me.address_detail, ''), '\\s+', '', 'g')) JOIN"
                + " ad_posting a ON a.property_id = p.id AND a.channel_id = :channel AND"
                + " a.deal_type = :deal AND "
                + LIVE
                + " WHERE me.id = :property AND me.office_id = :office AND p.deleted_at IS NULL"
                + " AND me.address IS NOT NULL)")
        .param("office", officeId)
        .param("channel", channelId)
        .param("property", propertyId)
        .param("deal", dealType.name())
        .query(Boolean.class)
        .single();
  }

  public List<PostingRow> list(PostingFilter filter, int limit) {
    StringBuilder where = new StringBuilder(" WHERE a.office_id = :office");
    Map<String, Object> params = new HashMap<>();
    params.put("office", filter.officeId());
    params.put("limit", limit);
    if (filter.propertyId() != null) {
      where.append(" AND a.property_id = :property");
      params.put("property", filter.propertyId());
    }
    if (filter.channelId() != null) {
      where.append(" AND a.channel_id = :channel");
      params.put("channel", filter.channelId());
    }
    if (filter.state() != null) {
      where.append(" AND a.state = :state");
      params.put("state", filter.state().name());
    }
    if (filter.attention() != null) {
      where.append(" AND a.attention = :attention");
      params.put("attention", filter.attention().name());
    }
    if (filter.beforeId() != null) {
      where.append(" AND a.id < :before");
      params.put("before", filter.beforeId());
    }
    return jdbcClient
        .sql(SELECT + where + " ORDER BY a.id DESC LIMIT :limit")
        .params(params)
        .query((rs, rowNum) -> row(rs))
        .list();
  }

  public Long insert(
      Long officeId,
      Long channelId,
      Long propertyId,
      DealType dealType,
      AdContentView content,
      Long membershipId,
      Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO ad_posting (office_id, channel_id, property_id, deal_type, state,"
                + " confirmed_content, confirmed_by_membership_id, confirmed_at, checked_at,"
                + " created_at, updated_at) VALUES (:office, :channel, :property, :deal, 'READY',"
                + " CAST(:content AS jsonb), :member, :now, :now, :now, :now) RETURNING id")
        .param("office", officeId)
        .param("channel", channelId)
        .param("property", propertyId)
        .param("deal", dealType.name())
        .param("content", json(content))
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public void reconfirm(Long postingId, AdContentView content, Long membershipId, Instant now) {
    update(
        postingId,
        "confirmed_content = CAST(:content AS jsonb), confirmed_by_membership_id = :member,"
            + " confirmed_at = :now",
        params("content", json(content), "member", membershipId),
        now);
  }

  public void exported(Long postingId, Instant now) {
    update(postingId, "exported_content = confirmed_content, exported_at = :now", Map.of(), now);
  }

  public void posted(Long postingId, Instant postedAt, String url, String ref, Instant now) {
    update(
        postingId,
        "state = 'POSTED', live_content = exported_content, posted_at = :at,"
            + " external_url = :url, external_ref = :ref",
        params("at", Timestamp.from(postedAt), "url", url, "ref", ref),
        now);
  }

  public void withdrawn(Long postingId, Instant at, AdWithdrawReason reason, Instant now) {
    update(
        postingId,
        "state = 'WITHDRAWN', attention = 'NONE', attention_reasons = '', withdrawn_at = :at,"
            + " withdraw_reason = :reason",
        params("at", Timestamp.from(at), "reason", reason.name()),
        now);
  }

  public void cancelled(Long postingId, Instant now) {
    update(
        postingId,
        "state = 'CANCELLED', attention = 'NONE', attention_reasons = ''",
        Map.of(),
        now);
  }

  public void attention(Long postingId, AdAttention attention, List<String> reasons, Instant now) {
    update(
        postingId,
        "attention = :attention, attention_reasons = :reasons",
        params("attention", attention.name(), "reasons", String.join(",", reasons)),
        now);
  }

  public void task(Long postingId, Long taskId, Long membershipId) {
    jdbcClient
        .sql("UPDATE ad_posting SET task_id = :task, task_membership_id = :member WHERE id = :id")
        .param("task", taskId)
        .param("member", membershipId)
        .param("id", postingId)
        .update();
  }

  public void checked(Long propertyId, Instant now) {
    jdbcClient
        .sql("UPDATE ad_posting a SET checked_at = :now WHERE a.property_id = :id AND " + LIVE)
        .param("now", Timestamp.from(now))
        .param("id", propertyId)
        .update();
  }

  public List<PropertyKey> dueForCheck(Instant before, int limit) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT d.office_id, d.property_id FROM (SELECT a.office_id, a.property_id"
                + " FROM ad_posting a WHERE "
                + LIVE
                + " AND a.checked_at < :before ORDER BY a.checked_at, a.id LIMIT :limit) d"
                + " ORDER BY d.property_id")
        .param("before", Timestamp.from(before))
        .param("limit", limit)
        .query((rs, rowNum) -> new PropertyKey(rs.getLong(1), rs.getLong(2)))
        .list();
  }

  public void event(
      Long officeId, Long postingId, AdEventAction action, Long membershipId, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO ad_posting_event (office_id, posting_id, action, membership_id,"
                + " created_at) VALUES (:office, :posting, :action, :member, :now)")
        .param("office", officeId)
        .param("posting", postingId)
        .param("action", action.name())
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .update();
  }

  public List<EventRow> events(Long postingId, int limit) {
    return jdbcClient
        .sql(
            "SELECT action, membership_id, created_at FROM ad_posting_event WHERE posting_id = :id"
                + " ORDER BY id DESC LIMIT :limit")
        .param("id", postingId)
        .param("limit", limit)
        .query(
            (rs, rowNum) ->
                new EventRow(
                    rs.getString(1), rs.getObject(2, Long.class), rs.getTimestamp(3).toInstant()))
        .list();
  }

  public boolean activeCustomer(Long officeId, Long customerId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM customer WHERE id = :id AND office_id = :office AND"
                + " deleted_at IS NULL)")
        .param("id", customerId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public Long insertInflow(
      PostingRow posting, LocalDate receivedOn, Long customerId, Long membershipId, Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO ad_inflow (office_id, posting_id, channel_id, received_on, customer_id,"
                + " recorded_by_membership_id, created_at) VALUES (:office, :posting, :channel,"
                + " :received, :customer, :member, :now) RETURNING id")
        .param("office", posting.officeId())
        .param("posting", posting.id())
        .param("channel", posting.channelId())
        .param("received", receivedOn)
        .param("customer", customerId)
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public List<InflowRow> inflows(Long postingId, Long beforeId, int limit) {
    return jdbcClient
        .sql(
            "SELECT id, received_on, customer_id, recorded_by_membership_id FROM ad_inflow WHERE"
                + " posting_id = :posting AND id < :before ORDER BY id DESC LIMIT :limit")
        .param("posting", postingId)
        .param("before", beforeId == null ? Long.MAX_VALUE : beforeId)
        .param("limit", limit)
        .query(
            (rs, rowNum) ->
                new InflowRow(
                    rs.getLong(1),
                    rs.getObject(2, LocalDate.class),
                    rs.getObject(3, Long.class),
                    rs.getLong(4)))
        .list();
  }

  public Optional<Long> inflowRecorder(Long officeId, Long postingId, Long inflowId) {
    return jdbcClient
        .sql(
            "SELECT recorded_by_membership_id FROM ad_inflow WHERE id = :id AND posting_id ="
                + " :posting AND office_id = :office")
        .param("id", inflowId)
        .param("posting", postingId)
        .param("office", officeId)
        .query(Long.class)
        .optional();
  }

  public void deleteInflow(Long inflowId) {
    jdbcClient.sql("DELETE FROM ad_inflow WHERE id = :id").param("id", inflowId).update();
  }

  private void update(Long postingId, String set, Map<String, Object> values, Instant now) {
    jdbcClient
        .sql(
            "UPDATE ad_posting SET "
                + set
                + ", updated_at = :now, version = version + 1 WHERE id = :id")
        .params(values)
        .param("now", Timestamp.from(now))
        .param("id", postingId)
        .update();
  }

  private static Map<String, Object> params(Object... pairs) {
    Map<String, Object> params = new HashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      params.put((String) pairs[i], pairs[i + 1]);
    }
    return params;
  }

  private String json(AdContentView content) {
    return objectMapper.writeValueAsString(content);
  }

  private AdContentView content(ResultSet rs, String column) throws SQLException {
    String value = rs.getString(column);
    return value == null ? null : objectMapper.readValue(value, AdContentView.class);
  }

  private PostingRow row(ResultSet rs) throws SQLException {
    String reasons = rs.getString("attention_reasons");
    String withdrawReason = rs.getString("withdraw_reason");
    return new PostingRow(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getLong("channel_id"),
        rs.getString("channel_name"),
        rs.getLong("property_id"),
        rs.getString("property_name"),
        DealType.valueOf(rs.getString("deal_type")),
        AdState.valueOf(rs.getString("state")),
        AdAttention.valueOf(rs.getString("attention")),
        reasons.isEmpty() ? List.of() : List.of(reasons.split(",")),
        content(rs, "confirmed_content"),
        rs.getLong("confirmed_by_membership_id"),
        instant(rs, "confirmed_at"),
        content(rs, "exported_content"),
        instant(rs, "exported_at"),
        content(rs, "live_content"),
        instant(rs, "posted_at"),
        rs.getString("external_url"),
        rs.getString("external_ref"),
        instant(rs, "withdrawn_at"),
        withdrawReason == null ? null : AdWithdrawReason.valueOf(withdrawReason),
        rs.getObject("task_id", Long.class),
        rs.getObject("task_membership_id", Long.class),
        rs.getLong("version"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
