package com.sairo.be.demo.service;

import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.util.List;
import java.util.Map;

public record DemoIdentity(long opsOperatorId, long billingOperatorId, Office gaon, Office narae) {

  public List<Long> officeIds() {
    return List.of(gaon.officeId(), narae.officeId());
  }

  public record Office(long officeId, Map<DemoPersona, Staff> staff) {

    public Staff staff(DemoPersona persona) {
      Staff found = staff.get(persona);
      if (found == null) {
        throw new IllegalArgumentException(persona.id());
      }
      return found;
    }

    public StaffPrincipal principal(DemoPersona persona) {
      return staff(persona).principal(officeId);
    }

    public long membershipId(DemoPersona persona) {
      return staff(persona).membershipId();
    }
  }

  public record Staff(long userId, long membershipId, String name, StaffRole role) {

    public StaffPrincipal principal(long officeId) {
      return new StaffPrincipal(userId, membershipId, officeId, name, role);
    }
  }
}
