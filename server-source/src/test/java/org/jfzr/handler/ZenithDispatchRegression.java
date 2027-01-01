// 【模块职责】逐一验证 65536 编号 × 4 开关组合的入口、冲突、隔离与分派开销。
// 【上游入口与下游输出】冻结旧入口声明与真实 GameHandler 表交叉验证；另可写出逐号表给双向协议审计。
// 【线程模型与不变量】单进程无网络、无库、无玩家数据；计时只含查表，不等价于完整业务。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增绑定须检查旧归属、载荷重叠和开关兼容；不得把二进制登记冒充业务成功。
package org.jfzr.handler;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.BufferedWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.protocol.ClientUplinkTable;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithDispatchRegression {
  // Independent frozen op sets from the previous handler precedence, not extracted from the new index.
  private static final BitSet ALWAYS = codes(
      0x008d, 0x0138, 0x04b1, 0x04b2, 0x09da, 0x0b0c, 0x0c66, 0x1080, 0x1299, 0x15d5,
      0x1687, 0x16c3, 0x1b1d, 0x2878, 0x28f6, 0x2ac8, 0x2f74, 0x3096, 0x3322, 0x37b0,
      0x395e, 0x3bb9, 0x3bbf, 0x3eec, 0x3f34, 0x3f91, 0x461b, 0x493e, 0x51d3, 0x59cb,
      0x59d4, 0x5be6, 0x6309, 0x63dd, 0x65d5, 0x67b6, 0x67ee, 0x6a7e, 0x6f91, 0x7171,
      0x7593, 0x75aa, 0x7672, 0x78a0, 0x7b9c, 0x7d77, 0x80ea, 0x81e7, 0x825b, 0x82c2, 0x8c56,
      0x8caf, 0x8d5c, 0x8fbc, 0x9033, 0x943f, 0x9587, 0x96c4, 0x97db, 0x9be5, 0x9cc7,
      0x9ccc, 0x9f50, 0xa02f, 0xa605, 0xa6b8, 0xa84e, 0xa99e, 0xaa2e, 0xaa5b, 0xb11e, 0xb41a,
      0xb566, 0xb685, 0xb9dc, 0xbb91, 0xbbc1, 0xbe87, 0xbedb, 0xbf61, 0xbf6a, 0xc1a1,
      0xc269, 0xc30d, 0xc43a, 0xc660, 0xc752, 0xc89d, 0xcc17, 0xd04f, 0xd102, 0xd20f,
      0xd559, 0xd67a, 0xd753, 0xe036, 0xe3bc, 0xe417, 0xe4da, 0xe61e, 0xe760, 0x44af,
      0xecb5, 0xee28, 0xefde, 0xf150, 0xf395, 0xf707, 0xf8f0, 0xf969, 0xfe97, 0xfeda,
      0xff23);
  private static final BitSet SOLO = codes(
      0x0641, 0x1089, 0x1537, 0x1996, 0x1c9a, 0x1f72, 0x27e2, 0x2845,
      0x2d1e, 0x2f1a, 0x31ba, 0x328c, 0x4bb9, 0x4df6, 0x60ed, 0x61e5, 0x6258,
      0x6f6b, 0x746b, 0x7c2a, 0x8d61, 0x9f4c, 0xa135, 0xa1f5, 0xa6b6, 0xadd9, 0xbd4d,
      0xbf00, 0xc356, 0xc9d5, 0xca0c, 0xcea8, 0xd1e1, 0xd3da, 0xd73c, 0xd823, 0xd84b, 0xdaff,
      0xde4f,
      0xe060, 0xe2a8, 0xe4e4, 0xe8df, 0xff24, 0xff4c);
  private static final BitSet EXPANSION = codes(
      0x0ba8, 0x0c24, 0x1192, 0x1259, 0x12a6, 0x135b, 0x1893, 0x1cdc, 0x2267, 0x24fc,
      0x31e4, 0x3356, 0x3894, 0x389b, 0x38e8, 0x3913, 0x3c1b, 0x402b, 0x4496, 0x4498,
      0x4c03, 0x4c4b, 0x4fbb, 0x544f, 0x54c1, 0x5a69, 0x5b01, 0x5d37, 0x632f, 0x70e6,
      0x70f6, 0x7151, 0x7373, 0x848b, 0x9077, 0x9510, 0x9631, 0x9d6a, 0x9e6c, 0xaa10,
      0xb1ca, 0xb4d4, 0xb5e2, 0xb7e4, 0xc50f, 0xc84e, 0xcb98, 0xccef, 0xd652, 0xdf8a,
      0xe292, 0xe6aa, 0xe990, 0xe9f1, 0xf077, 0xf3b8, 0xfca0);
  private static final BitSet DENY = codes(
      0x0019, 0x764e, 0xa528, 0x35df, 0x38f0, 0xa14c, 0xd9d9, 0xdce6);
  private static final BitSet PRE_CHARACTER = codes(
      4761, 0xD102, 0xF707, 46725, 58300, 52247, 36015, 27262, 14686, 43611, 48859,
      0x22E7, 0x3B22, 0x6995, 0x85BE, 0x9E2C, 0xD30B,
      0x3E07, 0xE411,
      0x97DB, 0x7B9C, 30099, 0x80EA);
  private static final int[] PRE_CHAR_BINARY_WHITELIST = {
      0x22E7, 0x3B22, 0x6995, 0x85BE, 0x9E2C, 0xD30B, 0x3E07, 0xE411
  };
  private static final BitSet LOADING_ALLOWED = codes(
      65175, 36188, 36915, 2828, 53775, 37951, 43611, 0x7B9C);
  private static final int SPACE = 65536;
  private static final UnifiedOpcodeDispatcher<GameHandler> INDEX = GameHandler.buildRoutes();
  private static volatile int digest;

  private static BitSet codes(int... numbers) {
    BitSet set = new BitSet();
    for (int n : numbers) {
      if (set.get(n)) {
        throw new AssertionError("duplicate reference");
      }
      set.set(n);
    }
    return set;
  }

  private static void reject(Runnable action) {
    try {
      action.run();
      throw new AssertionError("unsafe registration accepted");
    } catch (IllegalArgumentException | IllegalStateException expected) {
      if (expected.getMessage() == null) {
        throw new AssertionError(expected);
      }
    }
  }

  private static void checkBuilder() {
    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(DENY::get);
    UnifiedOpcodeDispatcher.Action<GameHandler> guard = (h, s, p) -> {
      throw new AssertionError("construction must not invoke an action");
    };
    reject(() -> builder.game("outside", guard, -1));
    reject(() -> builder.game("outside", guard, SPACE));
    reject(() -> builder.game("forbidden", guard, 0x19));
    builder.game("first", guard, 2);
    reject(() -> builder.game("duplicate", guard, 2));
    builder.register(Scope.SOLO, "solo", Preparation.POSITION, guard, 3);
    builder.register(Scope.VANILLA, "vanilla", Preparation.POSITION, guard, 3);
    reject(() -> builder.register(Scope.ENDGAME, "overlap", Preparation.POSITION, guard, 3));
    var fallback = new Target<>("original", Preparation.POSITION, guard);
    var snapshot = builder.freeze(n -> false, fallback, fallback);
    builder.game("late", guard, 4);
    if (snapshot.resolve(4, false, true) != fallback) {
      throw new AssertionError("table changed after freeze");
    }
    var gated =
        builder.freeze(
            n -> n == 5,
            n -> n == 2 || n == 0x19,
            n -> n == 2 || n == 0x19,
            fallback,
            fallback);
    if (gated.resolve(2, false, false).requiresCharacter()) {
      throw new AssertionError("whitelisted opcode must not require character");
    }
    if (!gated.resolve(2, false, false).allowDuringLoading()) {
      throw new AssertionError("loading-whitelisted opcode must allow during loading");
    }
    if (!gated.resolve(3, true, false).requiresCharacter()
        || !gated.resolve(5, false, false).requiresCharacter()
        || !gated.resolve(4, false, true).requiresCharacter()
        || !gated.resolve(0x19, false, false).requiresCharacter()) {
      throw new AssertionError("non-whitelisted or isolated opcode must require character");
    }
    if (gated.resolve(3, true, false).allowDuringLoading()
        || gated.resolve(5, false, false).allowDuringLoading()
        || gated.resolve(4, false, true).allowDuringLoading()
        || gated.resolve(0x19, false, false).allowDuringLoading()) {
      throw new AssertionError("non-whitelisted or isolated opcode must deny during loading");
    }
    if (INDEX.resolve(-1, false, false) != null || INDEX.resolve(SPACE, false, false) != null) {
      throw new AssertionError("out-of-range alias");
    }
    checkBuilderScopedFallback(guard);
    for (int slotOp : new int[] {OpcodeCatalog.OP_SWAP_SELECT_SLOT, OpcodeCatalog.OP_SORT_SELECT_SLOT}) {
      if (!OpcodeCatalog.isPreCharacterBinaryAllowed(slotOp)
          || OpcodeCatalog.isPreCharacterSecondPassword(slotOp)) {
        throw new AssertionError("unexpected pre-character binary classification: " + slotOp);
      }
      var target = INDEX.resolve(slotOp, false, false);
      if (!"binary".equals(target.name()) || target.requiresCharacter() || target.allowDuringLoading()) {
        throw new AssertionError("unexpected select-slot route flags: " + slotOp);
      }
    }
  }

  private static void checkBuilderScopedFallback(UnifiedOpcodeDispatcher.Action<GameHandler> guard) {
    var scopedBuilder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(DENY::get);
    scopedBuilder.register(Scope.SOLO, "solo-only", Preparation.POSITION, guard, 10);
    scopedBuilder.register(Scope.ENDGAME, "endgame-only", Preparation.IMMEDIATE, guard, 11);
    scopedBuilder.register(Scope.VANILLA, "vanilla-only", Preparation.SESSION, guard, 12);
    var wire = new Target<>("binary", Preparation.SESSION, guard);
    var unknown = new Target<>("unregistered", Preparation.UNREGISTERED, guard);
    var table =
        scopedBuilder.freeze(
            n -> n >= 10 && n <= 14,
            n -> n == 14,
            n -> false,
            wire,
            unknown);
    if (table.resolve(10, false, false).preparation() != Preparation.UNREGISTERED
        || table.resolve(10, false, true).preparation() != Preparation.UNREGISTERED
        || !"solo-only".equals(table.resolve(10, true, false).name())
        || !"solo-only".equals(table.resolve(10, true, true).name())) {
      throw new AssertionError("SOLO-scoped opcode leaked to VANILLA binary fallback");
    }
    if (table.resolve(11, false, false).preparation() != Preparation.UNREGISTERED
        || table.resolve(11, true, false).preparation() != Preparation.UNREGISTERED
        || !"endgame-only".equals(table.resolve(11, true, true).name())) {
      throw new AssertionError("ENDGAME-scoped opcode leaked to VANILLA/SOLO binary fallback");
    }
    if (!"vanilla-only".equals(table.resolve(12, false, false).name())
        || table.resolve(12, true, false).preparation() != Preparation.UNREGISTERED
        || table.resolve(12, true, true).preparation() != Preparation.UNREGISTERED) {
      throw new AssertionError("VANILLA-scoped opcode leaked to SOLO/ENDGAME binary fallback");
    }
    if (!"binary".equals(table.resolve(13, false, false).name())
        || !"binary".equals(table.resolve(13, true, false).name())
        || !"binary".equals(table.resolve(13, true, true).name())
        || !table.resolve(13, false, false).requiresCharacter()) {
      throw new AssertionError("pure binary opcode must resolve to binary in all modes");
    }
    if (!"binary".equals(table.resolve(14, false, false).name())
        || table.resolve(14, false, false).requiresCharacter()) {
      throw new AssertionError("pre-character pure binary opcode must keep gate and binary route");
    }
  }

  private static String phase21Owner(int op) {
    return switch (op) {
      case 0x0968, 0x6789, 0xda66, 0xb515, 0xd7f6, 0x34d1, 0x5aa7, 0xb7e0,
          0xf938, 0xdc60, 0x0c5d, 0x6cdf, 0xeb58, 0xa535, 0x6b28, 0xea12,
          0x0541, 0x15a8, 0x77f7, 0xef22, 0xfd38, 0xbf0f, 0x1114, 0x7f54 ->
          "combat.statusBuffAction";
      case 0xf901, 0xf902, 0xf903, 0xf904, 0xf905, 0xf906 -> "endgame.rift";
      case 0x082f, 0x22e3, 0x327f, 0x4063, 0x4247, 0x4350, 0x6ed8, 0x6fcb,
          0x77d2, 0x8192, 0x8674, 0x8712, 0xa12b, 0xc01a, 0xc3a1, 0xea01,
          0xf0b6 -> "social.party";
      case 0xfe79 -> "social.megaphone";
      case 0x66dc, 0xa8b2, 0x1379 -> "aoi.movement";
      default -> null;
    };
  }

  private static String expected(int op, boolean solo, boolean expansion) {
    if (DENY.get(op)) {
      return "isolated";
    }
    if (phase21Owner(op) != null || ALWAYS.get(op) || solo && (SOLO.get(op) || expansion && EXPANSION.get(op))) {
      return "direct";
    }
    if (SOLO.get(op) || EXPANSION.get(op)) {
      return "unregistered";
    }
    if (P12BinaryWireCodec.supportsC2s(op)) {
      return "binary";
    }
    return "unregistered";
  }

  private static String actual(Target<GameHandler> target) {
    if (target.preparation() == Preparation.ISOLATED) {
      if (target.action() != null) {
        throw new AssertionError("isolated request is executable");
      }
      return "isolated";
    }
    if (target.action() == null) {
      throw new AssertionError("handler missing");
    }
    if (target.name().equals("binary") || target.name().equals("unregistered")) {
      return target.name();
    }
    return "direct";
  }

  private static void verifyMode(boolean solo, boolean expansion, BufferedWriter out) throws Exception {
    int direct = 0;
    int schema = 0;
    int isolated = 0;
    int preCharacter = 0;
    int loadingAllowed = 0;
    for (int op = 0; op < SPACE; op++) {
      var target = INDEX.resolve(op, solo, expansion);
      String kind = actual(target);
      String owner = phase21Owner(op);
      if (owner != null && !owner.equals(target.name())) {
        throw new AssertionError("wrong Phase 21 owner: " + op + " " + target.name());
      }
      if (!expected(op, solo, expansion).equals(kind)) {
        throw new AssertionError("different route: " + op + " " + target.name());
      }
      boolean allowPreChar = PRE_CHARACTER.get(op);
      if (OpcodeCatalog.isPreCharacterAllowed(op) != allowPreChar) {
        throw new AssertionError("pre-character catalog mismatch: " + op);
      }
      if (target.requiresCharacter() == allowPreChar) {
        throw new AssertionError("wrong requiresCharacter gate: " + op + " " + target.name());
      }
      if (allowPreChar) {
        boolean allowedBinary =
            "binary".equals(kind) && OpcodeCatalog.isPreCharacterBinaryAllowed(op);
        if (!"direct".equals(kind) && !allowedBinary) {
          throw new AssertionError("pre-character opcode is not direct: " + op);
        }
        preCharacter++;
      }
      boolean allowLoading = LOADING_ALLOWED.get(op);
      if (OpcodeCatalog.isAllowedDuringLoading(op) != allowLoading) {
        throw new AssertionError("loading allowlist catalog mismatch: " + op);
      }
      if (target.allowDuringLoading() != allowLoading) {
        throw new AssertionError("wrong allowDuringLoading gate: " + op + " " + target.name());
      }
      if (allowLoading) {
        if (!"direct".equals(kind)) {
          throw new AssertionError("loading-allowed opcode is not direct: " + op);
        }
        loadingAllowed++;
      }

      if ("unregistered".equals(kind) && target.preparation() != Preparation.UNREGISTERED) {
        throw new AssertionError("unregistered slot must use UNREGISTERED: " + op + " " + target.preparation());
      }
      if (!"unregistered".equals(kind) && target.preparation() == Preparation.UNREGISTERED) {
        throw new AssertionError("registered slot must not use UNREGISTERED: " + op + " " + target.name());
      }
      if ("direct".equals(kind)) {
        direct++;
      } else if ("binary".equals(kind)) {
        schema++;
      } else if ("isolated".equals(kind)) {
        isolated++;
      }
      if (out != null && !"unregistered".equals(kind)) {
        out.write(op + "\t" + solo + "\t" + expansion + "\t" + target.name() + "\t" + target.preparation() + "\n");
      }
    }
    if (preCharacter != PRE_CHARACTER.cardinality()) {
      throw new AssertionError("expected exactly " + PRE_CHARACTER.cardinality() + " pre-character opcodes, got " + preCharacter);
    }
    if (loadingAllowed != LOADING_ALLOWED.cardinality()) {
      throw new AssertionError("expected exactly " + LOADING_ALLOWED.cardinality() + " loading-allowed opcodes, got " + loadingAllowed);
    }
    System.out.printf("solo=%b expansion=%b direct=%d binary=%d isolated=%d preCharacter=%d loadingAllowed=%d%n",
        solo, expansion, direct, schema, isolated, preCharacter, loadingAllowed);
  }

  private static void verifyScopedModeMatrix() {
    int pureBinary = 0;
    for (int op = 0; op < SPACE; op++) {
      var vanilla = INDEX.resolve(op, false, false);
      var vanillaExp = INDEX.resolve(op, false, true);
      var solo = INDEX.resolve(op, true, false);
      var endgame = INDEX.resolve(op, true, true);
      boolean soloOrEndgameDirect = "direct".equals(actual(solo)) || "direct".equals(actual(endgame));
      if (soloOrEndgameDirect && ("binary".equals(actual(vanilla)) || "binary".equals(actual(vanillaExp)))) {
        throw new AssertionError("scoped opcode fell back to binary in VANILLA: 0x" + Integer.toHexString(op));
      }
      if (SOLO.get(op) || EXPANSION.get(op)) {
        if (!isRejectedPreparation(vanilla.preparation()) || !isRejectedPreparation(vanillaExp.preparation())) {
          throw new AssertionError("SOLO/ENDGAME opcode not rejected in VANILLA: 0x" + Integer.toHexString(op));
        }
      }
      if (EXPANSION.get(op) && !SOLO.get(op) && !isRejectedPreparation(solo.preparation())) {
        throw new AssertionError("ENDGAME opcode not rejected in SOLO: 0x" + Integer.toHexString(op));
      }
      if (!DENY.get(op) && phase21Owner(op) == null && !ALWAYS.get(op)
          && !SOLO.get(op) && !EXPANSION.get(op) && P12BinaryWireCodec.supportsC2s(op)) {
        if (!"binary".equals(actual(vanilla)) || !"binary".equals(actual(solo)) || !"binary".equals(actual(endgame))) {
          throw new AssertionError("pure binary opcode broken: 0x" + Integer.toHexString(op));
        }
        pureBinary++;
      }
    }
    if (pureBinary == 0) {
      throw new AssertionError("expected at least one pure binary opcode");
    }
    for (int op : new int[] {0x9F50, 0xD73C}) {
      if (INDEX.resolve(op, false, false).preparation() != Preparation.UNREGISTERED
          || INDEX.resolve(op, false, true).preparation() != Preparation.UNREGISTERED) {
        throw new AssertionError("expected UNREGISTERED in VANILLA for 0x" + Integer.toHexString(op));
      }
      if (!"economy.order".equals(INDEX.resolve(op, true, false).name())
          || !"economy.order".equals(INDEX.resolve(op, true, true).name())) {
        throw new AssertionError("expected economy.order in SOLO/ENDGAME for 0x" + Integer.toHexString(op));
      }
    }
  }

  private static boolean isRejectedPreparation(Preparation preparation) {
    return preparation == Preparation.UNREGISTERED || preparation == Preparation.ISOLATED;
  }

  private static void verifyVanillaScopedRejection() throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResCamel = System.getProperty("jfzr.resourceRoot");
    String prevSolo = System.getProperty("singleplayer.rebalance.enabled");
    String prevFrame = System.getProperty("jfzr.frame.mode");
    Path work = Files.createTempDirectory("zenith-vanilla-scope-");
    Path dbPath = work.resolve("vanilla.sqlite");
    try {
      Path resourceRoot = prepareMinimalResourceRoot(work);
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resourceRoot.toString());
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      System.setProperty("singleplayer.rebalance.enabled", "false");
      System.setProperty("jfzr.frame.mode", "framed");
      try (var ctx = openContext(ServerConfig.load())) {
        if (ctx.database().solo().enabled()) {
          throw new AssertionError("VANILLA fixture must disable solo mode");
        }
        var account = new AccountDao(ctx.database()).findOrCreate("vanilla_scope_fixture", "");
        var actor = new CharacterDao(ctx.database()).create(account.id(), 0, "VanillaHero", 1);
        var handler = new GameHandler(ctx);
        var channel = new EmbeddedChannel();
        try {
          var session = new Session("vanilla-scope-session", channel, Stage.GAME);
          session.account("vanilla_scope_fixture");
          session.selectCharacter(actor);
          session.villageEntry(true);
          handler.onPacket(session, new Packet(0x9F50, new byte[16]));
          handler.onPacket(session, new Packet(0xD73C, new byte[16]));
          if (handler.unregisteredOpcodeHits() != 2L) {
            throw new AssertionError("expected 2 unregistered hits, got " + handler.unregisteredOpcodeHits());
          }
          if (!channel.outboundMessages().isEmpty()) {
            throw new AssertionError("VANILLA rejection must not emit outbound packets");
          }
        } finally {
          channel.finishAndReleaseAll();
        }
      }
      assertZeroProgressionStateRows(dbPath);
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resource.root", prevRes);
      restoreProperty("jfzr.resourceRoot", prevResCamel);
      restoreProperty("singleplayer.rebalance.enabled", prevSolo);
      restoreProperty("jfzr.frame.mode", prevFrame);
      deleteRecursively(work);
    }
  }

  private static void assertZeroProgressionStateRows(Path dbPath) throws Exception {
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        var check = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'p12_progression_state'");
        var exists = check.executeQuery()) {
      if (!exists.next()) {
        return;
      }
      try (var countStmt = conn.prepareStatement("SELECT COUNT(*) FROM p12_progression_state");
          var rs = countStmt.executeQuery()) {
        if (rs.next() && rs.getLong(1) != 0L) {
          throw new AssertionError("p12_progression_state must have 0 rows, got " + rs.getLong(1));
        }
      }
    }
  }

  private static Path prepareMinimalResourceRoot(Path work) throws Exception {
    Path resourceRoot = work.resolve("Resource");
    Path formula = resourceRoot.resolve("Common/Script/Formula/ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n");
    return resourceRoot;
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    var database = new Database(config.databasePath(), config.soloBalance());
    try {
      database.applySchema();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, database);
    } catch (Exception failure) {
      database.close();
      throw failure;
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void sweep(int times) {
    int value = 0;
    int op = 271;
    for (int i = 0; i < times; i++) {
      op = (op * 25173 + 13849) & 65535;
      var target = INDEX.resolve(op, (i & 4) == 0, (i & 8) != 0);
      value += target.name().length();
      if (target.requiresCharacter()) {
        value++;
      }
      if (target.allowDuringLoading()) {
        value += 2;
      }
    }
    digest = value;
  }

  private static void measure() {
    var platform = ManagementFactory.getThreadMXBean();
    if (!(platform instanceof com.sun.management.ThreadMXBean heap)
        || !heap.isThreadAllocatedMemorySupported()) {
      System.out.println("allocation meter unavailable");
      return;
    }
    heap.setThreadAllocatedMemoryEnabled(true);
    long tid = Thread.currentThread().threadId();
    sweep(2_000_000);
    int count = 8_388_608;
    long allocated = heap.getThreadAllocatedBytes(tid);
    long start = System.nanoTime();
    sweep(count);
    long elapsed = System.nanoTime() - start;
    long used = heap.getThreadAllocatedBytes(tid) - allocated;
    System.out.printf("lookup-only count=%d allocated=%d ns=%d guard=%d%n", count, used, elapsed, digest);
    if (used > 0) {
      throw new AssertionError("unexpected lookup allocation");
    }
  }

  private static void checkAllowlistTable() {
    int[] loadingBlocked = {0x97DB, 0x1299, 0xB685, 0xD102, 0xF707, 0xE3BC};
    for (int op : loadingBlocked) {
      if (OpcodeCatalog.isAllowedDuringLoading(op)
          || INDEX.resolve(op, true, false).allowDuringLoading()) {
        throw new AssertionError("loading gate must block op=0x" + Integer.toHexString(op));
      }
    }
    int[] loadingAllowed = {0xFE97, 0x8D5C, 0x9033, 0x0B0C, 0xAA5B, 0xD20F, 37951};
    for (int op : loadingAllowed) {
      if (!OpcodeCatalog.isAllowedDuringLoading(op)
          || !INDEX.resolve(op, true, false).allowDuringLoading()) {
        throw new AssertionError("loading gate must allow op=0x" + Integer.toHexString(op));
      }
    }
    int[] preCharBlocked = {0x97DB, 0x7593};
    for (int op : preCharBlocked) {
      if (OpcodeCatalog.isPreCharacterAllowed(op)
          || !INDEX.resolve(op, true, false).requiresCharacter()) {
        throw new AssertionError("pre-character gate must block op=0x" + Integer.toHexString(op));
      }
    }
    int[] preCharAllowed = {0x1299, 0x80EA};
    for (int op : preCharAllowed) {
      if (!OpcodeCatalog.isPreCharacterAllowed(op)
          || INDEX.resolve(op, true, false).requiresCharacter()) {
        throw new AssertionError("pre-character gate must allow op=0x" + Integer.toHexString(op));
      }
    }
  }

  private static final int[] DIRECT_OWNED_OVERLAP = {
      0x082F, 0x22E3, 0x327F, 0x4063, 0x4247, 0x4350, 0x6ED8, 0x6FCB,
      0x77D2, 0x8192, 0x8674, 0x8712, 0xA12B, 0xC01A, 0xC3A1, 0xEA01,
      0xF0B6, 0x67B6, 0xA84E, 0xFE79
  };

  private static void verifyP12DirectOwnedOverlap() {
    int count = 0;
    for (int op : DIRECT_OWNED_OVERLAP) {
      if (!P12WaveRouter.isDirectOwnedOverlap(op)) {
        throw new AssertionError("missing P12 DIRECT_OWNED_OVERLAP entry: 0x" + Integer.toHexString(op));
      }
      if (P12WaveRouter.isRedlineOpcode(op)) {
        throw new AssertionError("direct-owned overlap must not be redlined: 0x" + Integer.toHexString(op));
      }
      var target = INDEX.resolve(op, true, true);
      if (!"direct".equals(actual(target))) {
        throw new AssertionError("overlap opcode must resolve to direct route: 0x" + Integer.toHexString(op));
      }
      count++;
    }
    if (count != 20) {
      throw new AssertionError("expected 20 direct-owned overlap opcodes, got " + count);
    }
  }

  private static void verifyClientUplinkTableAlignment() {
    var all = ClientUplinkTable.all();
    for (var entry : all.entrySet()) {
      int op = entry.getKey();
      int disposition = (Integer) entry.getValue()[0];
      var target = INDEX.resolve(op, true, true);
      boolean routed =
          target.preparation() != Preparation.UNREGISTERED
              && target.preparation() != Preparation.ISOLATED;
      int expectedDisposition = routed ? ClientUplinkTable.REPLY : ClientUplinkTable.RECORD;
      if (disposition != expectedDisposition) {
        throw new AssertionError(
            "ClientUplinkTable mismatch op=0x"
                + Integer.toHexString(op)
                + " route="
                + target.name()
                + " disposition="
                + disposition
                + " expected="
                + expectedDisposition);
      }
    }
  }

  public static void verifyPreCharacterBinaryWhitelist() throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResCamel = System.getProperty("jfzr.resourceRoot");
    String prevSolo = System.getProperty("singleplayer.rebalance.enabled");
    String prevFrame = System.getProperty("jfzr.frame.mode");
    Path work = Files.createTempDirectory("zenith-prechar-binary-");
    Path dbPath = work.resolve("prechar.sqlite");
    try {
      Path resourceRoot = prepareMinimalResourceRoot(work);
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resourceRoot.toString());
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      System.setProperty("singleplayer.rebalance.enabled", "true");
      System.setProperty("jfzr.frame.mode", "framed");
      try (var ctx = openContext(ServerConfig.load())) {
        try {
          runPreCharacterBinaryAssertions(ctx);
        } finally {
          P12WaveRouter.shutdownBatchEngine(ctx.database());
        }
      }
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resource.root", prevRes);
      restoreProperty("jfzr.resourceRoot", prevResCamel);
      restoreProperty("singleplayer.rebalance.enabled", prevSolo);
      restoreProperty("jfzr.frame.mode", prevFrame);
      deleteRecursively(work);
    }
  }

  private static void runPreCharacterBinaryAssertions(GameContext ctx) throws Exception {
    var account = new AccountDao(ctx.database()).findOrCreate("prechar_bin_fixture", "");
    var handler = new GameHandler(ctx);
    var channel = new EmbeddedChannel();
    try {
      Session authPreChar = new Session("prechar-auth", channel, Stage.GAME);
      authPreChar.account("prechar_bin_fixture");
      authPreChar.accountId(account.id());
      authPreChar.characterId(-1);
      authPreChar.villageEntry(false);
      ctx.sessions().claimAccountOwnership(authPreChar);

      int tryHandleBlocked = verifyWhitelistedPreCharBinary(ctx, handler, authPreChar, channel);
      verifyPreCharBinaryGuards(ctx, account, channel);
      int nonWhitelistBlocked = verifyNonWhitelistedPreCharBinary(ctx, handler, authPreChar, channel);
      if (tryHandleBlocked != 0) {
        throw new AssertionError("expected tryHandleBlocked=0, got " + tryHandleBlocked);
      }
      System.out.printf(
          "PRE_CHARACTER_BINARY_WHITELIST PASS totalPreCharBinary=%d tryHandleBlocked=%d nonWhitelistBlocked=%d%n",
          PRE_CHAR_BINARY_WHITELIST.length, tryHandleBlocked, nonWhitelistBlocked);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static int verifyWhitelistedPreCharBinary(
      GameContext ctx, GameHandler handler, Session authPreChar, EmbeddedChannel channel) {
    int blocked = 0;
    for (int op : PRE_CHAR_BINARY_WHITELIST) {
      if (!OpcodeCatalog.isPreCharacterBinaryAllowed(op)) {
        throw new AssertionError("whitelist opcode missing in OpcodeCatalog: 0x" + Integer.toHexString(op));
      }
      drainOutbound(channel);
      authPreChar.secondPasswordRequired(false);
      authPreChar.secondPasswordAuthenticated(false);
      boolean handled = P12WaveRouter.tryHandle(ctx, authPreChar, signedPacket(op, new byte[0]));
      int routerReplies = drainOutbound(channel);
      if (!handled || routerReplies <= 0) {
        blocked++;
        throw new AssertionError(
            "P12WaveRouter.tryHandle blocked pre-character op=0x"
                + Integer.toHexString(op)
                + " handled=" + handled + " replies=" + routerReplies);
      }
      authPreChar.secondPasswordRequired(false);
      authPreChar.secondPasswordAuthenticated(false);
      handler.onPacket(authPreChar, signedPacket(op, new byte[0]));
      int handlerReplies = drainOutbound(channel);
      if (handlerReplies <= 0) {
        throw new AssertionError(
            "GameHandler.onPacket emitted no reply for pre-character op=0x" + Integer.toHexString(op));
      }
    }
    return blocked;
  }

  private static void verifyPreCharBinaryGuards(
      GameContext ctx, AccountDao.Account account, EmbeddedChannel channel) {
    Session unauth = new Session("prechar-unauth", channel, Stage.GAME);
    unauth.account("unauth_prechar_user");
    unauth.accountId(0L);
    unauth.characterId(-1);
    ctx.sessions().claimAccountOwnership(unauth);

    Session nonOwner = new Session("prechar-non-owner", channel, Stage.GAME);
    nonOwner.account("ghost_prechar_user");
    nonOwner.accountId(account.id());
    nonOwner.characterId(-1);

    Session revoked = new Session("prechar-revoked", channel, Stage.GAME);
    revoked.account("revoked_prechar_user");
    revoked.accountId(account.id());
    revoked.characterId(-1);
    ctx.sessions().claimAccountOwnership(revoked);
    revoked.revoke();

    Session loading = new Session("prechar-loading", channel, Stage.GAME);
    loading.account("loading_prechar_user");
    loading.accountId(account.id());
    loading.characterId(-1);
    ctx.sessions().claimAccountOwnership(loading);
    loading.gate().open("prechar-loading-test");

    for (int op : PRE_CHAR_BINARY_WHITELIST) {
      Packet pkt = new Packet(op, new byte[0]);
      List<Packet> sink = new ArrayList<>();
      if (P12WaveRouter.tryHandle(ctx, unauth, pkt) || drainOutbound(channel) > 0) {
        throw new AssertionError("unauthenticated tryHandle must block op=0x" + Integer.toHexString(op));
      }
      if (P12WaveRouter.dispatch(ctx.database(), unauth, pkt, sink::add) || !sink.isEmpty()) {
        throw new AssertionError("unauthenticated dispatch must block op=0x" + Integer.toHexString(op));
      }
      if (P12WaveRouter.tryHandle(ctx, nonOwner, pkt) || drainOutbound(channel) > 0) {
        throw new AssertionError("non-owner tryHandle must block op=0x" + Integer.toHexString(op));
      }
      if (P12WaveRouter.tryHandle(ctx, revoked, pkt) || drainOutbound(channel) > 0) {
        throw new AssertionError("revoked tryHandle must block op=0x" + Integer.toHexString(op));
      }
      if (P12WaveRouter.tryHandle(ctx, loading, pkt) || drainOutbound(channel) > 0) {
        throw new AssertionError("loading-gate tryHandle must block op=0x" + Integer.toHexString(op));
      }
    }
  }

  private static int verifyNonWhitelistedPreCharBinary(
      GameContext ctx, GameHandler handler, Session authPreChar, EmbeddedChannel channel) {
    int blockedCount = 0;
    for (int op = 0; op < SPACE; op++) {
      if (!P12BinaryWireCodec.supportsC2s(op)
          || OpcodeCatalog.isPreCharacterBinaryAllowed(op)
          || P12WaveRouter.isRedlineOpcode(op)
          || P12WaveRouter.isDirectOwnedOverlap(op)) {
        continue;
      }
      Packet pkt = new Packet(op, new byte[0]);
      List<Packet> sink = new ArrayList<>();
      if (P12WaveRouter.tryHandle(ctx, authPreChar, pkt) || drainOutbound(channel) > 0) {
        throw new AssertionError("non-whitelisted P12 op leaked in tryHandle: 0x" + Integer.toHexString(op));
      }
      if (P12WaveRouter.dispatch(ctx.database(), authPreChar, pkt, sink::add) || !sink.isEmpty()) {
        throw new AssertionError("non-whitelisted P12 op leaked in dispatch: 0x" + Integer.toHexString(op));
      }
      if ("binary".equals(INDEX.resolve(op, true, true).name())) {
        handler.onPacket(authPreChar, pkt);
        if (drainOutbound(channel) > 0) {
          throw new AssertionError(
              "non-whitelisted P12 op emitted reply in GameHandler: 0x" + Integer.toHexString(op));
        }
      }
      blockedCount++;
    }
    if (blockedCount == 0) {
      throw new AssertionError("expected non-whitelisted P12 binary opcodes to be checked");
    }
    return blockedCount;
  }

  private static Packet signedPacket(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = 1;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private static int drainOutbound(EmbeddedChannel channel) {
    int count = 0;
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      io.netty.util.ReferenceCountUtil.release(msg);
      count++;
    }
    return count;
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && "--pre-char-binary-only".equals(args[0])) {
      verifyPreCharacterBinaryWhitelist();
      return;
    }
    checkBuilder();
    checkAllowlistTable();
    verifyP12DirectOwnedOverlap();
    verifyClientUplinkTableAlignment();
    if (args.length != 1) {
      throw new IllegalArgumentException("provide a new report path");
    }
    try (var file = Files.newBufferedWriter(Path.of(args[0]), java.nio.file.StandardOpenOption.CREATE_NEW)) {
      verifyMode(false, false, file);
      verifyMode(false, true, file);
      verifyMode(true, false, file);
      verifyMode(true, true, file);
    }
    verifyScopedModeMatrix();
    verifyVanillaScopedRejection();
    verifyPreCharacterBinaryWhitelist();
    measure();
  }
}
