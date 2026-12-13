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
