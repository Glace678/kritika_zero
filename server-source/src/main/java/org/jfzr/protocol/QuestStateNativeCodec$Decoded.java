package org.jfzr.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record QuestStateNativeCodec$Decoded(
    int opcode, Map<String, Object> values, List<QuestStateNativeCodec$Field> fields) {
  public QuestStateNativeCodec$Decoded(
      int opcode, Map<String, Object> values, List<QuestStateNativeCodec$Field> fields) {
    values = Collections.unmodifiableMap(new LinkedHashMap(values));
    fields = List.copyOf(fields);
    this.opcode = opcode;
    this.values = values;
    this.fields = fields;
  }
}
