package com.sairo.be.domain.visit.repository;

import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class CobrokerageOfferRepository {

  public record OfferRow(
      Long id,
      Long approvalId,
      Long propertyId,
      Long ownerOfficeId,
      String ownerOfficeName,
      Long granteeOfficeId,
      String granteeOfficeName,
      Long granteeMembershipId,
      Long offeredByMembershipId,
      boolean sharePrice,
      boolean shareAddressDetail,
      Instant offeredAt,
      Instant respondBy,
      Instant expiresAt,
      Instant respondedAt,
      Long grantId,
      String state,
      String propertyName,
      String propertyAddress,
      String propertyAddressDetail,
      String categoryName,
      List<String> dealTypes) {}

  public record OfferInsert(
      Long approvalId,
      Long propertyId,
      Long ownerOfficeId,
      Long granteeOfficeId,
      Long granteeMembershipId,
      Long offeredByMembershipId,
      boolean sharePrice,
      boolean shareAddressDetail,
      Instant offeredAt,
      Instant respondBy,
      Instant expiresAt) {}

  public record EventRow(String eventType, String side, Long actorId, Instant occurredAt) {}

  public record DealRow(String dealType, Long salePrice, Long deposit, Long monthlyRent) {}

  private static final String STATE =
      "CASE WHEN o.status = 'PENDING' AND (o.respond_by <= :now OR a.revoked_at IS NOT NULL OR"
          + " a.valid_until <= :now OR p.deleted_at IS NOT NULL) THEN 'EXPIRED' WHEN"
          + " o.status = 'ACCEPTED' AND NOT (g.revoked_at IS NULL AND (g.expires_at IS NULL OR"
          + " g.expires_at > :now) AND a.revoked_at IS NULL AND a.valid_until > :now) THEN 'ENDED'"
          + " ELSE o.status END";

  private static final String SELECT =
      "SELECT o.*, ow.name AS owner_name, gr.name AS grantee_name, p.name AS property_name,"
          + " p.address, p.address_detail, c.name AS category_name, (SELECT"
          + " string_agg(f.deal_type, ',' ORDER BY f.deal_type) FROM property_offer f WHERE"
          + " f.property_id = p.id AND f.status IN ('AVAILABLE','NEGOTIATING')) AS deal_types, "
          + STATE
          + " AS state FROM visit_cobrokerage_offer o JOIN property_access_approval a ON a.id ="
          + " o.approval_id JOIN property p ON p.id = o.property_id JOIN property_category c ON"
          + " c.id = p.category_id JOIN office ow ON ow.id = o.owner_office_id JOIN office gr ON"
          + " gr.id = o.grantee_office_id LEFT JOIN visit_property_apply_grant g ON g.id ="
          + " o.grant_id";

  private final JdbcClient jdbcClient;

  public CobrokerageOfferRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Long insert(OfferInsert row) {
    return jdbcClient
        .sql(
            "INSERT INTO visit_cobrokerage_offer (approval_id, property_id, owner_office_id,"
                + " grantee_office_id, grantee_membership_id, offered_by_membership_id,"
                + " share_price, share_address_detail, offered_at, respond_by, expires_at, status)"
                + " VALUES (:approval, :property, :owner, :grantee, :member, :offeredBy, :price,"
                + " :detail, :now, :respondBy, :expires, 'PENDING') RETURNING id")
        .param("approval", row.approvalId())
        .param("property", row.propertyId())
        .param("owner", row.ownerOfficeId())
        .param("grantee", row.granteeOfficeId())
        .param("member", row.granteeMembershipId())
        .param("offeredBy", row.offeredByMembershipId())
        .param("price", row.sharePrice())
        .param("detail", row.shareAddressDetail())
        .param("now", Timestamp.from(row.offeredAt()))
        .param("respondBy", Timestamp.from(row.respondBy()))
        .param("expires", row.expiresAt() == null ? null : Timestamp.from(row.expiresAt()))
        .query(Long.class)
        .single();
  }

  public Optional<OfferRow> find(Long offerId, Instant now) {
    return jdbcClient
        .sql(SELECT + " WHERE o.id = :id")
        .param("id", offerId)
        .param("now", Timestamp.from(now))
        .query((rs, rowNum) -> offer(rs))
        .optional();
  }

  public boolean lock(Long offerId) {
    return jdbcClient
        .sql("SELECT id FROM visit_cobrokerage_offer WHERE id = :id FOR UPDATE")
        .param("id", offerId)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  public List<OfferRow> pendingFor(Long approvalId, Long granteeOfficeId, Instant now) {
    return jdbcClient
        .sql(
            SELECT
                + " WHERE o.approval_id = :approval AND o.grantee_office_id = :grantee AND"
                + " o.status = 'PENDING' ORDER BY o.id")
        .param("approval", approvalId)
        .param("grantee", granteeOfficeId)
        .param("now", Timestamp.from(now))
        .query((rs, rowNum) -> offer(rs))
        .list();
  }

  public List<OfferRow> pageByApproval(Long approvalId, Instant now, int limit, long offset) {
    return jdbcClient
        .sql(
            SELECT
                + " WHERE o.approval_id = :approval ORDER BY o.id DESC LIMIT :limit OFFSET"
                + " :offset")
        .param("approval", approvalId)
        .param("now", Timestamp.from(now))
        .param("limit", limit)
        .param("offset", offset)
        .query((rs, rowNum) -> offer(rs))
        .list();
  }

  public List<OfferRow> pageReceived(
      Long officeId, Long membershipId, String state, Instant now, int limit, long offset) {
    var query =
        jdbcClient
            .sql(
                SELECT
                    + " WHERE o.grantee_office_id = :office AND (o.grantee_membership_id IS NULL"
                    + " OR o.grantee_membership_id = :member)"
                    + (state == null ? "" : " AND " + STATE + " = :state")
                    + " ORDER BY o.id DESC LIMIT :limit OFFSET :offset")
            .param("office", officeId)
            .param("member", membershipId)
            .param("now", Timestamp.from(now))
            .param("limit", limit)
            .param("offset", offset);
    if (state != null) {
      query = query.param("state", state);
    }
    return query.query((rs, rowNum) -> offer(rs)).list();
  }

  public Set<Long> addressDetailSharedRequests(
      Collection<Long> requestIds, boolean offersShared, StaffPrincipal viewer, Instant now) {
    if (requestIds.isEmpty()) {
      return Set.of();
    }
    return new HashSet<>(
        jdbcClient
            .sql(
                "SELECT r.id FROM visit_request r JOIN visit_property_apply_grant g ON g.id ="
                    + " r.access_grant_id JOIN property_access_approval a ON a.id = g.approval_id"
                    + " WHERE r.id IN (:requests) AND ((g.offer_address_scope IS NULL AND NOT"
                    + " EXISTS (SELECT FROM visit_cobrokerage_offer o WHERE o.grant_id = g.id)) OR"
                    + " (:offers AND g.offer_address_scope = 'SHARED' AND g.grantee_office_id ="
                    + " :office AND (:owner OR (:agent AND (g.grantee_membership_id IS NULL OR"
                    + " g.grantee_membership_id = :member))) AND"
                    + ApplyGrantRepository.ACTIVE
                    + "))")
            .param("requests", requestIds)
            .param("offers", offersShared)
            .param("office", viewer.officeId())
            .param("member", viewer.membershipId())
            .param("owner", viewer.role() == StaffRole.OWNER)
            .param("agent", viewer.role() == StaffRole.AGENT)
            .param("now", Timestamp.from(now))
            .query(Long.class)
            .list());
  }

  public List<Long> expirePendingOfProperty(Long propertyId) {
    return jdbcClient
        .sql(
            "UPDATE visit_cobrokerage_offer SET status = 'EXPIRED' WHERE property_id = :property"
                + " AND status = 'PENDING' RETURNING id")
        .param("property", propertyId)
        .query(Long.class)
        .list();
  }

  public void accept(Long offerId, Long grantId, Long membershipId, Instant now) {
    jdbcClient
        .sql(
            "UPDATE visit_cobrokerage_offer SET status = 'ACCEPTED', grant_id = :grant,"
                + " responded_at = :now, responded_by_membership_id = :member WHERE id = :id")
        .param("grant", grantId)
        .param("now", Timestamp.from(now))
        .param("member", membershipId)
        .param("id", offerId)
        .update();
  }

  public void decline(Long offerId, Long membershipId, Instant now) {
    jdbcClient
        .sql(
            "UPDATE visit_cobrokerage_offer SET status = 'DECLINED', responded_at = :now,"
                + " responded_by_membership_id = :member WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("member", membershipId)
        .param("id", offerId)
        .update();
  }

  public void close(Long offerId, String status) {
    jdbcClient
        .sql("UPDATE visit_cobrokerage_offer SET status = :status WHERE id = :id")
        .param("status", status)
        .param("id", offerId)
        .update();
  }

  public void recordEvent(
      Long offerId, String eventType, String side, Long membershipId, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO visit_cobrokerage_event (offer_id, event_type, side, actor_membership_id,"
                + " occurred_at) VALUES (:offer, :type, :side, :member, :now)")
        .param("offer", offerId)
        .param("type", eventType)
        .param("side", side)
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .update();
  }

  public List<EventRow> events(Long offerId) {
    return jdbcClient
        .sql(
            "SELECT event_type, side, actor_membership_id, occurred_at FROM"
                + " visit_cobrokerage_event WHERE offer_id = :offer ORDER BY id")
        .param("offer", offerId)
        .query(
            (rs, rowNum) ->
                new EventRow(
                    rs.getString("event_type"),
                    rs.getString("side"),
                    rs.getObject("actor_membership_id", Long.class),
                    rs.getTimestamp("occurred_at").toInstant()))
        .list();
  }

  public List<DealRow> activeDeals(Long propertyId) {
    return jdbcClient
        .sql(
            "SELECT deal_type, sale_price, deposit_amount, monthly_rent_amount FROM property_offer"
                + " WHERE property_id = :property AND status IN ('AVAILABLE','NEGOTIATING') ORDER"
                + " BY deal_type")
        .param("property", propertyId)
        .query(
            (rs, rowNum) ->
                new DealRow(
                    rs.getString("deal_type"),
                    rs.getObject("sale_price", Long.class),
                    rs.getObject("deposit_amount", Long.class),
                    rs.getObject("monthly_rent_amount", Long.class)))
        .list();
  }

  private static OfferRow offer(ResultSet rs) throws SQLException {
    return new OfferRow(
        rs.getLong("id"),
        rs.getLong("approval_id"),
        rs.getLong("property_id"),
        rs.getLong("owner_office_id"),
        rs.getString("owner_name"),
        rs.getLong("grantee_office_id"),
        rs.getString("grantee_name"),
        rs.getObject("grantee_membership_id", Long.class),
        rs.getLong("offered_by_membership_id"),
        rs.getBoolean("share_price"),
        rs.getBoolean("share_address_detail"),
        ApplyGrantRepository.instant(rs, "offered_at"),
        ApplyGrantRepository.instant(rs, "respond_by"),
        ApplyGrantRepository.instant(rs, "expires_at"),
        ApplyGrantRepository.instant(rs, "responded_at"),
        rs.getObject("grant_id", Long.class),
        rs.getString("state"),
        rs.getString("property_name"),
        rs.getString("address"),
        rs.getString("address_detail"),
        rs.getString("category_name"),
        rs.getString("deal_types") == null
            ? List.of()
            : List.of(rs.getString("deal_types").split(",")));
  }
}
