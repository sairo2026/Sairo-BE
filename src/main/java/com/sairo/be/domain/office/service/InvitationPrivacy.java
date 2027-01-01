package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.domain.office.repository.MembershipRecordRepository.Row;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class InvitationPrivacy {

  private static final String VISIBLE_ONLY =
      " AND NOT (m.request_source = 'INVITE' AND m.invitation_accepted_at IS NULL AND m.approved_at"
          + " IS NULL)";

  private final boolean enabled;

  public InvitationPrivacy(
      @Value("${sairo.office.private-invitations.enabled:false}") boolean enabled) {
    this.enabled = enabled;
  }

  public boolean enabled() {
    return enabled;
  }

  void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  boolean visible(Row row) {
    return !enabled
        || row.requestSource() != OfficeRequestSource.INVITE
        || row.invitationAcceptedAt() != null
        || row.approvedAt() != null;
  }

  String visibleFilter() {
    return enabled ? VISIBLE_ONLY : "";
  }
}
