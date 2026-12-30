package com.sairo.be.domain.visit.repository;

import com.sairo.be.domain.visit.entity.ConsentGuestNoticeAck;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ConsentGuestNoticeAckRepository
    extends JpaRepository<ConsentGuestNoticeAck, Long> {

  @Query(
      "select count(a) > 0 from ConsentGuestNoticeAck a where a.officeId = :officeId and"
          + " a.acknowledgedAt = :at and a.approverProfileId = :profileId and a.actionType ="
          + " :actionType and a.termsCode = :termsCode and a.termsVersion = :termsVersion")
  boolean acknowledged(
      @Param("officeId") Long officeId,
      @Param("at") Instant at,
      @Param("profileId") Long profileId,
      @Param("actionType") String actionType,
      @Param("termsCode") String termsCode,
      @Param("termsVersion") String termsVersion);
}
