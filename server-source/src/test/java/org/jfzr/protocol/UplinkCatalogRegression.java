// 【职责】确认按业务域拆分目录后，每个已知编号、处置、名字、备注和遍历次序保持一致。
// 【上下游】对比拆分前实际 Java 目录的冻结数据摘要；另核对未知编号和可变快照隔离。
// 【不变量】目录注释不等于业务处理或授权；这个测试不声称报文发生了兑换、作战或持久化。
// 【复核】修改真实功能须有对应的领域测试，并明确解释为什么目录摘要需要改变。
package org.jfzr.protocol;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class UplinkCatalogRegression {
  private static final String ORIGINAL =
      "693e2d9e1afb4296e8d826d4c59d63262b04fc46bfb497ee4913907364e18247";

  public static void main(String[] args) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    var rows = ClientUplinkTable.all();
    int recorded = 0;
    try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      for (var entry : rows.entrySet()) {
        int opcode = entry.getKey();
        var row = entry.getValue();
        int state = ClientUplinkTable.disposition(opcode);
        if (!ClientUplinkTable.known(opcode) || !row[0].equals(state) ||
            !row[1].equals(ClientUplinkTable.name(opcode)) || !row[2].equals(ClientUplinkTable.note(opcode))) {
          throw new AssertionError("snapshot lookup differs: " + opcode);
        }
        out.writeInt(opcode);
        out.writeInt(state);
        out.writeUTF((String) row[1]);
        out.writeUTF((String) row[2]);
        row[1] = null;
        if (ClientUplinkTable.name(opcode) == null) {
          throw new AssertionError("caller mutated the diagnostic table");
        }
        if (state == ClientUplinkTable.RECORD) {
          recorded++;
        }
      }
    }
    if (!ORIGINAL.equals(HexFormat.of().formatHex(digest.digest())) || rows.size() != 261 || recorded != 213) {
      throw new AssertionError("ordered diagnostics differ from the unmodified baseline");
    }
    if (ClientUplinkTable.disposition(-1) != -1 || ClientUplinkTable.known(-1)) {
      throw new AssertionError("unknown entry was accepted");
    }
    System.out.println("261 ordered definitions verified; 213 record labels, no gameplay asserted");
  }
}
