package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.dto.response.OfficeMembershipListItemResponse;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.RoleGroup;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.StatusFilter;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WithdrawnMemberDisplay;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OfficeMemberListService {

  private static final String DISPLAY_NAME_MATCH =
      "lower(CASE WHEN u.account_status = 'WITHDRAWN' THEN :withdrawnPrefix ||"
          + " coalesce(' ' || m.withdrawn_alias_no, '') ELSE u.name END) LIKE :keyword ESCAPE '\\'";

  private static final String ACCEPTED_ONLY =
      " AND NOT (m.status = 'PENDING' AND m.request_source = 'INVITE' AND"
          + " m.invitation_accepted_at IS NULL)";

  private final JdbcClient jdbcClient;
  private final CoOwnerAccess coOwners;
  private final String visibleFilter;

  public OfficeMemberListService(
      JdbcClient jdbcClient,
      CoOwnerAccess coOwners,
      @Value("${sairo.office.hide-unaccepted-invitations:false}") boolean hideUnaccepted) {
    this.jdbcClient = jdbcClient;
    this.coOwners = coOwners;
    this.visibleFilter = hideUnaccepted ? ACCEPTED_ONLY : "";
  }

  @Transactional(readOnly = true)
  public PageResponse<OfficeMembershipListItemResponse> list(
      StaffPrincipal principal, String statusParam, PageQuery pageQuery) {
    return list(principal, statusParam, null, pageQuery);
  }

  @Transactional(readOnly = true)
  public PageResponse<OfficeMembershipListItemResponse> list(
      StaffPrincipal principal, String statusParam, String keywordParam, PageQuery pageQuery) {
    boolean owner = coOwners.managesStaff(principal);
    Set<OfficeMembershipStatus> statuses =
        StatusFilter.parse(
            statusParam, OfficeMembershipStatus.class, EnumSet.of(OfficeMembershipStatus.APPROVED));
    if (!owner
        && (statuses.contains(OfficeMembershipStatus.PENDING)
            || statuses.contains(OfficeMembershipStatus.SUSPENDED))) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    String keyword = keyword(keywordParam);
    String inList = String.join(",", statuses.stream().map(s -> "'" + s.name() + "'").toList());
    String keywordFilter = visibleFilter + (keyword == null ? "" : " AND " + DISPLAY_NAME_MATCH);
    long total =
        bind(
                jdbcClient.sql(
                    "SELECT count(*) FROM office_membership m JOIN app_user u ON u.id = m.user_id"
                        + " WHERE m.office_id = :office AND m.status IN ("
                        + inList
                        + ")"
                        + keywordFilter),
                keyword)
            .param("office", principal.officeId())
            .query(Long.class)
            .single();
    List<OfficeMembershipListItemResponse> items =
        bind(
                jdbcClient.sql(
                    "SELECT m.id, m.user_id, m.role, m.status, m.approved_at, m.request_source,"
                        + " m.invitation_accepted_at, m.invitation_expires_at, m.created_at,"
                        + " m.updated_at, m.version, m.qualification_number,"
                        + " m.employment_report_confirmed, m.training_confirmed,"
                        + " m.withdrawn_alias_no, m.legal_identity, m.legal_identity_confirmed_at,"
                        + " u.name, u.account_status FROM office_membership m"
                        + " JOIN app_user u ON u.id = m.user_id WHERE m.office_id = :office AND"
                        + " m.status IN ("
                        + inList
                        + ")"
                        + keywordFilter
                        + " ORDER BY m.id LIMIT :limit OFFSET :offset"),
                keyword)
            .param("office", principal.officeId())
            .param("limit", pageQuery.size())
            .param("offset", (long) pageQuery.page() * pageQuery.size())
            .query(
                (rs, i) -> {
                  String name =
                      WithdrawnMemberDisplay.name(
                          "WITHDRAWN".equals(rs.getString("account_status")),
                          rs.getString("name"),
                          (Integer) rs.getObject("withdrawn_alias_no"));
                  String status = rs.getString("status");
                  if (!owner) {
                    return new OfficeMembershipListItemResponse(
                        rs.getLong("id"),
                        null,
                        name,
                        rs.getString("role"),
                        RoleGroup.of(rs.getString("role")),
                        status,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null);
                  }
                  OfficeRequestSource source =
                      OfficeRequestSource.valueOf(rs.getString("request_source"));
                  Timestamp created = rs.getTimestamp("created_at");
                  Timestamp invitationExpires = rs.getTimestamp("invitation_expires_at");
                  boolean pending = "PENDING".equals(status);
                  var expiresAt =
                      !pending
                          ? null
                          : source == OfficeRequestSource.INVITE
                              ? invitationExpires.toInstant()
                              : created.toInstant().plus(Duration.ofDays(30));
                  Timestamp approved = rs.getTimestamp("approved_at");
                  Timestamp accepted = rs.getTimestamp("invitation_accepted_at");
                  Timestamp legalIdentityConfirmed = rs.getTimestamp("legal_identity_confirmed_at");
                  return new OfficeMembershipListItemResponse(
                      rs.getLong("id"),
                      rs.getLong("user_id"),
                      name,
                      rs.getString("role"),
                      RoleGroup.of(rs.getString("role")),
                      status,
                      approved == null ? null : TimeRules.toDisplayOffset(approved.toInstant()),
                      source.name(),
                      TimeRules.toDisplayOffset(expiresAt),
                      accepted == null ? null : TimeRules.toDisplayOffset(accepted.toInstant()),
                      rs.getString("qualification_number"),
                      (Boolean) rs.getObject("employment_report_confirmed"),
                      (Boolean) rs.getObject("training_confirmed"),
                      "APPROVED".equals(status),
                      principal.officeId(),
                      TimeRules.toDisplayOffset(created.toInstant()),
                      TimeRules.toDisplayOffset(rs.getTimestamp("updated_at").toInstant()),
                      rs.getLong("version"),
                      rs.getString("legal_identity"),
                      legalIdentityConfirmed == null
                          ? null
                          : TimeRules.toDisplayOffset(legalIdentityConfirmed.toInstant()),
                      LegalIdentityRules.needsConfirmation(
                          status, rs.getString("role"), rs.getString("legal_identity")));
                })
            .list();
    return PageResponse.of(items, pageQuery.page(), pageQuery.size(), total);
  }

  private static String keyword(String raw) {
    if (raw == null) {
      return null;
    }
    String stripped = raw.strip();
    if (stripped.isEmpty()) {
      return null;
    }
    if (InputRules.length(stripped) > InputRules.NAME_MAX) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(new FieldErrorItem("q", FieldErrorCode.TOO_LONG, "검색어가 너무 깁니다.")));
    }
    return stripped.toLowerCase();
  }

  private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec spec, String keyword) {
    if (keyword == null) {
      return spec;
    }
    return spec.param("withdrawnPrefix", WithdrawnMemberDisplay.PREFIX)
        .param(
            "keyword",
            "%" + keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
  }
}
