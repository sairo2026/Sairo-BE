package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.global.error.FieldErrorCode;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportNewFields {

  private final boolean enabled;

  public ImportNewFields(@Value("${sairo.migration.new-fields-enabled:false}") boolean enabled) {
    this.enabled = enabled;
  }

  public boolean allows(ImportTargetType type) {
    return enabled || type != ImportTargetType.CONTRACT;
  }

  public void requireAllowed(ImportTargetType type) {
    if (!allows(type)) {
      throw ImportRequestParser.invalid("targetType", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
  }

  public List<ImportTargetField> fields(ImportTargetType type) {
    List<ImportTargetField> fields = ImportTargetFields.forType(type);
    return enabled
        ? fields
        : fields.stream().filter(field -> !ImportTargetFields.isNew(field.field())).toList();
  }
}
