// 【模块职责】验证普通技能不会无条件套用刻印变体，并保留未启用、练习、对战、错配时的旧规则。
// 【上游入口与下游输出】仅由 ZenithBlessingRegression 的一次性空玩家投影创建已学角色；输出六段倍率和旧路对照。
// 【线程模型与不变量】使用独立施法器及内嵌通道，断言每段次序、支付次数和窗口上限；原始配置只在内存复制。
// 【安全修改指南（供人类与轻量 AI 阅读）】条件追加投射和推挤不算基础伤害；窗体测试不能冒充正式客户端命中计时。
package org.jfzr.combat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithNativeLaunchContract {
  private final GameContext context;
  private final Path root;

  private ZenithNativeLaunchContract(GameContext context, Path root) {
    this.context = context;
    this.root = root;
  }

  public static String verify(GameContext ctx, Path root, boolean solo, Session owner) throws Exception {
    require(owner.characterId() == 1 && owner.currentStage().equals("Ep01Stage01"));
    var suite = new ZenithNativeLaunchContract(ctx, root);
    suite.addStar();
    var channel = new EmbeddedChannel();
    try {
      var actor = new Session("test-launch", channel, Stage.GAME);
      actor.account("test-blessing-owner");
      actor.accountId(10);
      actor.playerSerial(31520);
      actor.actorStatusValues(Map.of("MaxHp", 1000d, "MaxMp", 100000d));
      actor.combatPlayerHp(1000);
      actor.currentStage(owner.currentStage());
      actor.characterId(1);
      var result = suite.measure(actor, solo);
      result.add(String.valueOf(suite.mismatches()));
      return String.join("\t", result);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void addStar() throws Exception {
    try (var db = context.database().open(); var sql = db.createStatement()) {
      require(sql.executeUpdate("""
          INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)
          SELECT 8,10,7,'test-eighth',CAST(ClassType AS INTEGER),70,0 FROM ClassInfo WHERE Id='F_LOLITA_03'
          """) == 1);
      int changed = sql.executeUpdate("""
          INSERT INTO character_skill(character_id,skill_id,level)
          SELECT c.id,s.Id,1 FROM game_character c JOIN ClassInfo k ON CAST(k.ClassType AS INTEGER)=c.class_id
          JOIN Skill s ON s.OwnerClassType=k.Id WHERE c.id=8 AND s.Id='StarRush'
          AND s.SkillType='ACTIVE' AND CAST(s.SkillDetailInfo_MinLevelToLearn AS INTEGER)<=c.level
          """);
      try (var rows = sql.executeQuery("""
          SELECT c.class_id, c.level, t.level, s.SkillDetailInfo_MinLevelToLearn
            FROM game_character c LEFT JOIN character_skill t ON t.character_id=c.id
            LEFT JOIN Skill s ON s.Id=t.skill_id WHERE c.id=8 AND t.skill_id='StarRush'
          """)) {
        if (!rows.next() || rows.getInt(1) != 21 || rows.getInt(2) != 70
            || rows.getInt(3) != 1 || rows.getInt(4) != 55 || rows.next()) {
          throw new AssertionError("expected exactly one legal level 1 StarRush; JDBC changes=" + changed);
        }
      }
    }
  }

  private ArrayList<String> measure(Session actor, boolean solo) throws Exception {
    var outputs = new ArrayList<String>();
    var live = context.nativeLaunches();
    List<Double> oldShot = paid(actor, "HandShot", null);
    List<Double> oldSpell = paid(actor, "MoltenCore", null);
    List<Double> shot = paid(actor, "HandShot", live);
    List<Double> spell = paid(actor, "MoltenCore", live);
    actor.characterId(8);
    List<Double> oldRush = paid(actor, "StarRush", null);
    List<Double> rush = paid(actor, "StarRush", live);
    require(oldShot.size() == 1 && oldSpell.size() == 1 && oldRush.size() == 4);
    require(!shot.equals(oldShot) == solo && !spell.equals(oldSpell) == solo && !rush.equals(oldRush) == solo);
    actor.characterId(1);
    for (String stage : List.of("RgEvent_Training01", "TestPvp", "unlisted-stage")) {
      actor.currentStage(stage);
      require(oldShot.equals(paid(actor, "HandShot", live)));
    }
    actor.currentStage("Ep01Stage01");
    actor.accountId(11);
    var shotDef = SkillCast.load(root).get(ItemHash.of("HandShot"));
    try (var db = context.database().open()) {
      require(!live.useBase(context.database(), root, db, actor, shotDef, 1, List.of(75d)));
    }
    for (var sequence : List.of(shot, spell, rush, oldShot, oldSpell, oldRush)) {
      sequence.forEach(value -> outputs.add(Double.toString(value)));
    }
    return outputs;
  }

  private List<Double> paid(Session actor, String name, NativeLaunchBook book) {
    var caster = new SkillCast();
    byte[] body = new PacketWriter().u32(ItemHash.of(name)).fieldTag("Param")
        .fieldTag("associative_array").u32(0).u16(0).f32(0.016f).toByteArray();
    actor.combatPlayerMp(100000);
    long now = System.nanoTime();
    require(caster.start(context.database(), root, actor, body, now, book));
    double balance = actor.combatPlayerMp();
    require(balance >= 0 && balance < 100000);
    require(!caster.start(context.database(), root, actor, body, now, book));
    require(actor.combatPlayerMp() == balance);
    var rates = new ArrayList<Double>();
    var def = SkillCast.load(root).get(ItemHash.of(name));
    for (int i = 0; i < def.hits(); i++) {
      var step = caster.take(now);
      require(step.skillId().equals(name) && step.segment() == i && step.castId() == 1);
      rates.add(step.rate());
    }
    require(caster.take(now) == null);
    return List.copyOf(rates);
  }

  private int mismatches() throws Exception {
    Path folder = root.resolve("Common/Database/Sdb");
    if (!Files.exists(folder)) {
      folder = root.resolveSibling("kritika_test/resource/Common/Database/Sdb");
    }
    var action = BlessingSdb.read(folder, "ActionList", "WARRIORHandShot");
    var shot = BlessingSdb.read(folder, "ProjectileList", "HandShot");
    var aura = BlessingSdb.read(folder, "ProjectileList", "MoltenCore_FireAura_Imprinting_Set_0203");
    String conditional = "MoltenCore_FireAura_Imprinting_Set_0203";
    require(NativeLaunchSdb.direct(copy(action), "HandShot").equals(Set.of("HandShot")));
    NativeLaunchSdb.attack(copy(shot), "HandShot", 100, null);
    NativeLaunchSdb.attack(copy(aura), conditional, 50, "MoltenCore");
    int rejected = reject(() -> NativeLaunchSdb.direct(copy(action), "HandShot_Add"));
    rejected += reject(() -> NativeLaunchSdb.direct(twice(action), "HandShot"));
    rejected += reject(() -> NativeLaunchSdb.attack(copy(shot), "HandShot", 75, null));
    rejected += reject(() -> NativeLaunchSdb.attack(copy(shot), "HandShot", 100, "HandShot"));
    rejected += reject(() -> NativeLaunchSdb.attack(copy(aura), conditional, 50, null));
    rejected += reject(() -> NativeLaunchSdb.attack(copy(aura), conditional, 50, "HandShot"));
    rejected += reject(() -> NativeLaunchSdb.attack(twice(shot), "HandShot", 100, null));
    return rejected;
  }

  private static ByteBuffer twice(ByteBuffer input) {
    var buffer = ByteBuffer.allocate(input.limit() * 2).order(ByteOrder.LITTLE_ENDIAN);
    return buffer.put(input.array()).put(input.array()).flip();
  }

  private static ByteBuffer copy(ByteBuffer input) {
    return input.duplicate().order(ByteOrder.LITTLE_ENDIAN);
  }

  private static int reject(Runnable operation) {
    try {
      operation.run();
    } catch (IllegalArgumentException expected) {
      return 1;
    }
    throw new AssertionError("unexpected proof accepted");
  }

  private static void require(boolean accepted) {
    if (!accepted) {
      throw new AssertionError("base launch evidence failed");
    }
  }
}
