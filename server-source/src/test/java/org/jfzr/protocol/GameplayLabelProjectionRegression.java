/* 【模块职责】核对普通玩法诊断标签的完整插入顺序与原文本，不调用协议处理器。
 * 【上下游】ClientGameplayDiagnostics 的自有纯数据投影。
 * 【不变量】顺序、标签、备注和分类必须逐项一致。
 * 【修改指南】在正常旧新构建分别运行，只比较静态诊断输出。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;

public final class GameplayLabelProjectionRegression {
  public static void main(String[] args) throws Exception {
    var table = new LinkedHashMap<Integer, Object[]>();
    ClientGameplayDiagnostics.register(table);
    var digest = MessageDigest.getInstance("SHA-256");
    for (var row : table.entrySet()) {
      String encoded = row.getKey() + ":" + Arrays.toString(row.getValue()) + "\n";
      digest.update(encoded.getBytes(StandardCharsets.UTF_8));
    }
    if (table.isEmpty()) {
      throw new AssertionError("empty ordinary gameplay diagnostics");
    }
    System.out.println("LABELS " + table.size() + " SHA " + HexFormat.of().formatHex(digest.digest()));
  }
}