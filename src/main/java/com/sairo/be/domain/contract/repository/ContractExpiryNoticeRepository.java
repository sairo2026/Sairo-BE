package com.sairo.be.domain.contract.repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 임대차 만기 알림의 대상 계약, 사무소별 알림 기간, 수신자를 읽고 쓴다. */
@Profile("!migrate")
@Repository
public class ContractExpiryNoticeRepository {

  /** leadDays가 null이면 사무소가 기간을 따로 정하지 않은 것이다. */
  public record Target(
      Long contractId,
      Long officeId,
      String propertyName,
      Long managingMembershipId,
      LocalDate leaseEndDate,
      List<Integer> leadDays) {}

  private static final String TARGETS =
      "SELECT c.id, c.office_id, p.name, c.managing_membership_id, c.lease_end_date,"
          + " o.expiry_notice_lead_days FROM contract c JOIN property p ON p.id = c.property_id"
          + " JOIN office o ON o.id = c.office_id WHERE c.contract_status = 'SIGNED' AND"
          + " c.deal_type IN ('JEONSE','MONTHLY') AND c.duplicate_excluded_at IS NULL";

  private final JdbcClient jdbcClient;

  public ContractExpiryNoticeRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  /** 체결된 전세·월세 가운데 중복 제외되지 않았고 만기일이 오늘부터 기준일 사이인 계약이다. 이미 만기가 지난 계약은 빠진다. */
  public List<Target> targets(LocalDate today, LocalDate limit) {
    return jdbcClient
        .sql(TARGETS + " AND c.lease_end_date BETWEEN :today AND :limit ORDER BY c.id")
        .param("today", today)
        .param("limit", limit)
        .query((rs, rowNum) -> target(rs))
        .list();
  }

  public void limitLockWait(Duration limit) {
    jdbcClient
        .sql("SELECT set_config('lock_timeout', :limit, true)")
        .param("limit", limit.toMillis() + "ms")
        .query(String.class)
        .single();
  }

  public void lock(Long contractId, boolean waiting) {
    jdbcClient
        .sql("SELECT id FROM contract WHERE id = :contract FOR UPDATE" + (waiting ? "" : " NOWAIT"))
        .param("contract", contractId)
        .query(Long.class)
        .optional();
  }

  public Optional<Target> find(Long contractId, LocalDate leaseEndDate) {
    return jdbcClient
        .sql(TARGETS + " AND c.id = :contract AND c.lease_end_date = :leaseEnd")
        .param("contract", contractId)
        .param("leaseEnd", leaseEndDate)
        .query((rs, rowNum) -> target(rs))
        .optional();
  }

  /** 사무소가 정한 알림 기간이다. 정하지 않았으면 null이다. */
  public List<Integer> findLeadDays(Long officeId) {
    return jdbcClient
        .sql("SELECT expiry_notice_lead_days FROM office WHERE id = :office")
        .param("office", officeId)
        .query((rs, rowNum) -> toDays(rs.getArray(1)))
        .optional()
        .orElse(null);
  }

  /** days가 null이면 기본값으로 되돌린다. */
  public void replaceLeadDays(Long officeId, List<Integer> days) {
    Short[] values =
        days == null ? null : days.stream().map(Integer::shortValue).toArray(Short[]::new);
    jdbcClient
        .sql(
            "UPDATE office SET expiry_notice_lead_days = :days, updated_at = now() WHERE id ="
                + " :office")
        .param("days", values)
        .param("office", officeId)
        .update();
  }

  /** 담당 중개사와 사무소의 승인된 대표 사용자를 겹치지 않게 돌려준다. */
  public List<Long> recipientUserIds(Long officeId, Long managingMembershipId) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT user_id FROM office_membership WHERE office_id = :office AND status"
                + " = 'APPROVED' AND role IN ('OWNER','AGENT') AND (id = :manager OR role ="
                + " 'OWNER') ORDER BY user_id")
        .param("office", officeId)
        .param("manager", managingMembershipId)
        .query(Long.class)
        .list();
  }

  private static Target target(ResultSet rs) throws SQLException {
    return new Target(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("name"),
        rs.getLong("managing_membership_id"),
        rs.getObject("lease_end_date", LocalDate.class),
        toDays(rs.getArray("expiry_notice_lead_days")));
  }

  private static List<Integer> toDays(Array array) throws SQLException {
    if (array == null) {
      return null;
    }
    Object[] raw = (Object[]) array.getArray();
    return Arrays.stream(raw).map(value -> ((Number) value).intValue()).toList();
  }
}
