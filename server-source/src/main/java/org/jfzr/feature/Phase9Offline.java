// 【模块职责】为尚无已证原生报文形状的 P9 业务提供离线维护入口。
// 【上游入口与下游输出】CLI 在停服隔离条件里构建 Phase9Endgame，按明确子命令执行。
// 【线程模型与不变量】可能写指定的本地库，不能把离线成功当成在线协议已接入。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅对明确授权的合成库测试，未知命令不尝试猜测。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;

/**
 * Local-only fallback for actions whose nested packet layout has not been established. Stop server
 * first.
 */
public final class Phase9Offline {
  private Phase9Offline() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      throw new IllegalArgumentException("CHARACTER_ID COMMAND [arguments]");
    }

    var config = ServerConfig.load();
    if (!Files.isRegularFile(Path.of(config.databasePath())) || !config.soloBalance().enabled()) {
      throw new IllegalStateException("Existing offline solo DB required");
    }

    try (Database db = new Database(config.databasePath(), config.soloBalance())) {
      Phase9Endgame.install(db);
      var game =
          new Phase9Endgame(db, Long.parseLong(args[0]), config.resourceRoot(), Clock.systemUTC());
      dispatch(game, args);
    }
  }

  static void dispatch(Phase9Endgame game, String[] inputCount) throws Exception {
    switch (inputCount[1]) {
      case "list" -> game.market().forEach(System.out::println);
      case "count" -> System.out.println(game.count(inputCount[2]));
      case "buy" ->
          game.buy(
              Long.parseLong(inputCount[2]),
              Integer.parseInt(inputCount[3]),
              UUID.fromString(inputCount[4]));
      case "redeem" -> game.redeem(inputCount[2], Integer.parseInt(inputCount[3]));
      case "explore" ->
          game.explore(Integer.parseInt(inputCount[2]), Integer.parseInt(inputCount[3]));
      case "return" -> System.out.println(game.returnPet(Integer.parseInt(inputCount[2])));
      case "sow" -> game.sow(inputCount[2]);
      case "harvest" -> game.harvest(Integer.parseInt(inputCount[2]));
      case "collect" -> System.out.println(game.collect(inputCount[2]));
      case "unlock" -> game.unlock(Integer.parseInt(inputCount[2]));
      case "activate" ->
          game.activate(Integer.parseInt(inputCount[2]), Integer.parseInt(inputCount[3]));
      case "change" ->
          game.change(Integer.parseInt(inputCount[2]), Integer.parseInt(inputCount[3]));
      case "save" -> game.save(Integer.parseInt(inputCount[2]));
      case "enhance" -> System.out.println(game.enhance(Integer.parseInt(inputCount[2])));
      default -> throw new IllegalArgumentException("Unknown local command");
    }
  }
}
