/*
 * 【模块职责】使用只读动作行验证脚本名、类型、速度、时长、后继和分支，所有反例仅在内存产生。
 * 【上游入口与下游输出】UniversalStageRegression 传入 ActionList.db；只汇报原生脚本核对和反例计数。
 * 【线程模型与不变量】单连接只读，原始文件与角色数据均不修改，不把动作名当作 NPC 的新身份。
 * 【安全修改指南（供人类与轻量 AI 阅读）】反例必须从已成功解析的同一条记录产生，禁止补齐截断字节。
 */
package org.jfzr.world.stage;

import static org.jfzr.world.stage.UniversalStageRegression.require;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import org.jfzr.world.stage.StageActionWitness.Signature;

final class StageScriptWitnessRegression {
  private StageScriptWitnessRegression() {}

  static int run(Path source) throws Exception {
    String owner = "Tutorial_GuideView";
    String action = "TutorialMove_SC2_01";
    var valid = new Signature(owner, action, "ALL", "NONE", 9f, "SelfDestroy");
    byte[] raw;
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + source.toUri() + "?mode=ro&immutable=1");
        var query = db.prepareStatement("SELECT ClassId,SerializedBinary FROM ActionList WHERE Hash=?")) {
      query.setInt(1, valid.key());
      try (var rows = query.executeQuery()) {
        require(rows.next() && owner.equals(rows.getString(1)), "missing native script");
        raw = rows.getBytes(2);
        require(!rows.next() && StageActionWitness.matches(raw, valid), "ambiguous native script");
      }
    }
    int rejected = 0;
    for (var changed : List.of(
        new Signature(owner, "TutorialMove_SC2_02", "ALL", "NONE", 9f, "SelfDestroy"),
        new Signature(owner, action, "PASSIVE", "NONE", 9f, "SelfDestroy"),
        new Signature(owner, action, "ALL", "MOVE_SPEED", 9f, "SelfDestroy"),
        new Signature(owner, action, "ALL", "NONE", Math.nextUp(9f), "SelfDestroy"),
        new Signature(owner, action, "ALL", "NONE", 9f, "SelfDestroy_2"))) {
      require(!StageActionWitness.matches(raw, changed), "wrong action witness");
      rejected++;
    }
    var reader = new StageListInput(raw);
    for (int i = 0; i < 4; i++) {
      reader.string();
    }
    int branch = reader.offset();
    for (int offset : new int[] {0, branch, branch + 24, branch + 64, branch + 174, branch + 178}) {
      var altered = raw.clone();
      altered[offset] ^= 1;
      require(!StageActionWitness.matches(altered, valid), "corrupt script branch accepted");
      rejected++;
    }
    for (int end : new int[] {0, 3, branch - 1, branch + 174, branch + 183}) {
      require(!StageActionWitness.matches(Arrays.copyOf(raw, end), valid), "truncated script accepted");
      rejected++;
    }
    return rejected;
  }
}
