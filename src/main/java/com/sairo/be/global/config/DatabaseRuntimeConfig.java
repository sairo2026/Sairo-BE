package com.sairo.be.global.config;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

@Profile("!migrate")
@Configuration(proxyBeanMethods = false)
class DatabaseRuntimeConfig {

  @Bean
  DatabaseRuntimeMode databaseRuntimeMode(
      @Value("${sairo.db.runtime-mode:LEGACY}") DatabaseRuntimeMode mode,
      @Value("${spring.flyway.enabled:true}") boolean flywayEnabled,
      @Value("${sairo.batch.enabled:false}") boolean batchEnabled,
      @Value("${sairo.bootstrap.operator.enabled:false}") boolean bootstrapOperatorEnabled) {
    if (mode != DatabaseRuntimeMode.LEGACY && flywayEnabled) {
      throw new IllegalStateException("Split runtime requires a separate Flyway process");
    }
    if (mode == DatabaseRuntimeMode.MEMBER && (batchEnabled || bootstrapOperatorEnabled)) {
      throw new IllegalStateException(
          "Batch and operator bootstrap belong on the operator runtime");
    }
    return mode;
  }

  @Bean
  SmartInitializingSingleton checkDatabaseRuntimeRole(
      DatabaseRuntimeMode mode,
      JdbcClient jdbc,
      Environment environment,
      @Value("${sairo.support.enterprise-quote-acceptance-enabled:false}")
          boolean enterpriseQuoteAcceptanceEnabled) {
    return () -> {
      if (mode == DatabaseRuntimeMode.LEGACY) {
        if (enterpriseQuoteAcceptanceEnabled && environment.matchesProfiles("prod")) {
          throw new IllegalStateException(
              "Enterprise quote acceptance requires split database roles in production");
        }
        return;
      }
      boolean valid =
          jdbc.sql(
                  """
                  SELECT current_user = :role AND session_user = :role
                     AND NOT has_database_privilege(current_database(), 'CREATE,TEMP')
                     AND NOT has_schema_privilege('public', 'CREATE')
                     AND has_table_privilege('public.office', 'SELECT')
                     AND has_table_privilege('public.operator_invitation', 'SELECT') = :operator
                     AND has_table_privilege('public.password_reset_token', 'SELECT') <> :operator
                     AND NOT has_table_privilege('public.flyway_schema_history', 'SELECT')
                     AND (:operator OR COALESCE(has_function_privilege(
                       to_regprocedure('public.sairo_lock_promotion_campaign(bigint)'), 'EXECUTE'), false))
                     AND (to_regclass('public.operator_trusted_device') IS NULL OR
                       has_table_privilege(to_regclass('public.operator_trusted_device'), 'SELECT') = :operator)
                     AND (to_regclass('public.operator_trusted_refresh_token') IS NULL OR
                       has_table_privilege(to_regclass('public.operator_trusted_refresh_token'), 'SELECT') = :operator)
                     AND (NOT :enterpriseQuoteAcceptanceEnabled OR (
                       to_regclass('public.enterprise_quote_acceptance_evidence') IS NOT NULL
                       AND has_table_privilege(to_regclass('public.enterprise_quote_acceptance_evidence'), 'SELECT') <> :operator
                       AND has_table_privilege(to_regclass('public.enterprise_quote_acceptance_evidence'), 'INSERT') <> :operator
                       AND NOT has_table_privilege(to_regclass('public.enterprise_quote_acceptance_evidence'),
                         'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')))
                  """)
              .param("role", mode.databaseRole)
              .param("operator", mode == DatabaseRuntimeMode.OPERATOR)
              .param("enterpriseQuoteAcceptanceEnabled", enterpriseQuoteAcceptanceEnabled)
              .query(Boolean.class)
              .single();
      if (!valid) {
        throw new IllegalStateException("Database role does not match the configured runtime mode");
      }
    };
  }
}
