/* 【模块职责】提供已知上行的诊断名称与去向说明。
 * 【上游入口与下游输出】GameHandler 未路由记录用 known、disposition、name；0xC356 与 0x4BB9 名称列于表中。
 * 【线程模型与不变量】表在静态初始化填充；诊断标志不是正式分派或成功授权。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增 opcode 先对照真实路由，再跑 ZenithDispatchRegression。
 */

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ClientUplinkTable {
  public static final int OP_SKILL_BAR_CHANGE = 65242;
  public static final int RECORD = 0;
  public static final int REPLY = 1;
  private static final Map<Integer, UplinkDefinition> DEFINITIONS = loadDefinitions();

  private ClientUplinkTable() {}

  private static Map<Integer, UplinkDefinition> loadDefinitions() {
    var ordered = new ArrayList<UplinkDefinition>();
    ordered.addAll(CombatUplinkDefinitions.ROWS);
    ordered.addAll(SocialUplinkDefinitions.ROWS);
    ordered.addAll(CompetitionUplinkDefinitions.ROWS);
    ordered.addAll(ProgressUplinkDefinitions.ROWS);
    ordered.addAll(DiagnosticUplinkDefinitions.ROWS);
    ordered.sort(Comparator.comparingInt(UplinkDefinition::catalogOrder));
    var byOpcode = new LinkedHashMap<Integer, UplinkDefinition>();
    for (var definition : ordered) {
      if (byOpcode.putIfAbsent(definition.opcode(), definition) != null) {
        throw new IllegalStateException("Duplicate uplink diagnostic opcode: " + definition.opcode());
      }
    }
    return Collections.unmodifiableMap(byOpcode);
  }

  public static boolean known(int opcode) {
    return DEFINITIONS.containsKey(opcode);
  }

  public static String name(int opcode) {
    var definition = DEFINITIONS.get(opcode);
    return definition == null ? null : definition.name();
  }

  public static int disposition(int opcode) {
    var definition = DEFINITIONS.get(opcode);
    return definition == null ? -1 : definition.disposition();
  }

  public static String note(int opcode) {
    var definition = DEFINITIONS.get(opcode);
    return definition == null ? null : definition.note();
  }

  public static Map<Integer, Object[]> all() {
    var snapshot = new LinkedHashMap<Integer, Object[]>();
    DEFINITIONS.forEach((opcode, definition) ->
        snapshot.put(opcode, new Object[] {definition.disposition(), definition.name(), definition.note()}));
    return Collections.unmodifiableMap(snapshot);
  }
}
