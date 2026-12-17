// 【模块职责】对四张原表做小范围差分反例，确保同名错配、重复动作和丢属性均不被接受。
// 【上游入口与下游输出】ZenithBlessingRegression 传入限测试的上下文，仅在内存构造不一致的配置副本。
// 【线程模型与不变量】无外部连接、无原表写入；每次反例先核对原始行能通过，避免把加载失败误当正确拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】只测自有配置解析器，禁止把商用原始记录放入仓库、日志或证据包。
package org.jfzr.combat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import org.jfzr.game.GameContext;

public final class ZenithBlessingContract {
  private ZenithBlessingContract() {}

  public static int verify(GameContext context, Path root, boolean solo) throws Exception {
    var entry = context.skillBlessings().find(context.database(), root, "MoltenCore");
    if (!solo) {
      require(entry == null);
      return 0;
    }
    require(entry != null && entry.changes().size() == 2);
    require(context.skillBlessings().find(context.database(), root, "HandShot") == null);
    require(context.skillBlessings().find(context.database(), root.resolve("other"), "MoltenCore") == null);
    var row = entry.rule();
    Path folder = root.resolve("Common/Database/Sdb");
    if (!Files.exists(folder)) {
      folder = root.resolveSibling("kritika_test/resource/Common/Database/Sdb");
    }
    var proof = BlessingXml.verify(root.resolve("Common/Database"), row);
    require(entry.changes().equals(proof.changes()) && proof.visuals().size() == 1);
    BlessingSdb.verify(folder, row, proof);
    var spell = BlessingSdb.read(folder, "SkillList", row.skill());
    var animation = BlessingSdb.read(folder, "ActionList", row.actorKey() + row.action());
    var buff = BlessingSdb.read(folder, "BuffList", row.buff());
    var delta = BlessingSdb.read(folder, "StatusDeltaInfo", row.delta());
    int rejected = reject(() -> BlessingSdb.skill(changed(spell, row.ownerType()), row));
    rejected += reject(() -> BlessingSdb.action(changed(animation, "AddBuffLevel_1"), row));
    rejected += reject(() -> BlessingSdb.action(repeated(animation), row));
    rejected += reject(() -> BlessingSdb.buff(changed(buff, row.delta()), row, proof.visuals()));
    rejected += reject(() -> BlessingSdb.buff(buff, row, java.util.List.of()));
    var partial = new HashMap<>(entry.changes());
    partial.remove("CriticalDamageRatePlusToMonster");
    require(partial.size() == 1);
    rejected += reject(() -> BlessingSdb.numbers(delta, row, partial));
    return rejected;
  }

  private static ByteBuffer changed(ByteBuffer original, String name) {
    byte[] copy = original.array().clone();
    byte[] text = name.getBytes(StandardCharsets.UTF_16LE);
    for (int i = copy.length - text.length; i >= 0; i--) {
      if (Arrays.equals(copy, i, i + text.length, text, 0, text.length)) {
        copy[i] ^= 1;
        return ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
      }
    }
    throw new AssertionError("fixture needs a reference");
  }

  private static ByteBuffer repeated(ByteBuffer original) {
    byte[] bytes = original.array();
    ByteBuffer twice = ByteBuffer.allocate(bytes.length * 2).order(ByteOrder.LITTLE_ENDIAN);
    return twice.put(bytes).put(bytes).flip();
  }

  private static int reject(Runnable operation) {
    try {
      operation.run();
    } catch (IllegalArgumentException expected) {
      return 1;
    }
    throw new AssertionError("inconsistent configuration accepted");
  }

  private static void require(boolean ok) {
    if (!ok) {
      throw new AssertionError("wrong blessing source scope");
    }
  }
}
