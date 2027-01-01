package com.sairo.be.domain.migration.repository;

final class PropertyEditorSql {

  private static final String EDITABLE =
      """
      EXISTS (
        SELECT FROM office_membership em JOIN app_user eu ON eu.id = em.user_id
         WHERE em.office_id = :office AND em.id = :member
           AND em.status = 'APPROVED' AND eu.account_status = 'ACTIVE'
           AND (em.role = 'OWNER'
             OR (em.role = 'AGENT' AND %s)
             OR (em.role = 'AGENT' AND p.managing_membership_id IS NOT NULL
               AND (p.managing_membership_id = em.id OR %s AND EXISTS (
                 SELECT FROM work_share es
                  WHERE es.office_id = em.office_id AND es.target_type = 'PROPERTY'
                    AND es.target_id = p.id AND es.membership_id = em.id)))
             OR ((em.role = 'AGENT' OR em.role = 'DEPUTY' AND %s)
               AND p.managing_membership_id IS NULL
               AND EXISTS (
                 SELECT FROM entity_lifecycle_event ee
                  WHERE ee.office_id = em.office_id AND ee.entity_type = 'PROPERTY'
                    AND ee.property_id = p.id AND ee.event_type = 'CREATED'
                    AND ee.recorded_by_membership_id = em.id)))
      )
      """;

  private PropertyEditorSql() {}

  static String editable(String shareCounts, String deputyCounts) {
    return EDITABLE.formatted("NOT :assignedOnly", shareCounts, deputyCounts);
  }

  static String editableByAssigned(String shareCounts, String deputyCounts) {
    return EDITABLE.formatted("false", shareCounts, deputyCounts);
  }
}
