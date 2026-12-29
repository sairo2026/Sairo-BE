package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class LargeTableMigrationTest {

  private static final List<String> FILES =
      List.of(
          "V143__add_quick_records.sql",
          "V144__add_work_calendar_and_personal_views.sql",
          "V145__add_delegation_open_task_and_inquiry.sql",
          "V146__add_record_scope.sql",
          "V155__add_contact_details.sql",
          "V161__add_task_importance_and_record_changes.sql");
  private static final Pattern EXISTING_TABLE_INDEX =
      Pattern.compile(
          "CREATE INDEX (\\w+)\\s+ON (?:public\\.)?(contract|contract_payment_schedule|contract_fee"
              + "|contract_fee_transaction|contract_payment_transaction|visit_schedule_item"
              + "|customer|property|task|work_assignment_event|work_share)\\b");

  private static String sql(String file) throws IOException {
    return Files.readString(Path.of("src/main/resources/db/migration", file)).replace("\r\n", "\n");
  }

  @Test
  void 기존_큰_표의_색인은_나눠_배포할_때_마이그레이션에서_만들지_않는다() throws IOException {
    for (String file : FILES) {
      String sql = sql(file);
      int guarded = sql.indexOf("sairo.defer_customer_phone_pair_backfill");
      Matcher matcher = EXISTING_TABLE_INDEX.matcher(sql);
      while (matcher.find()) {
        assertThat(guarded).as(file).isNotNegative().isLessThan(matcher.start());
        assertThat(sql).contains("to_regclass('public." + matcher.group(1) + "')");
      }
    }
  }

  @Test
  void 기존_표의_CHECK는_검증을_나눠_더한다() throws IOException {
    for (String file : FILES) {
      Matcher matcher =
          Pattern.compile("ADD CONSTRAINT[^;]*?CHECK[^;]*;", Pattern.DOTALL).matcher(sql(file));
      while (matcher.find()) {
        assertThat(matcher.group()).as(file).endsWith("NOT VALID;");
      }
    }
  }
}
