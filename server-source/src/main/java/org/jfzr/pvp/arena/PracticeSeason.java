/*
 * 【模块职责】在本地离线训练中逐帧重演赛季对战；只认本机时间轴重算并与原生端全帧校验一致的结果。
 * 【上游入口与下游输出】zenith_practice_ladder.py 经标准输入传校正后的两席动作，标准输出提供逐场裁决。
 * 【线程模型与不变量】一个进程顺序消费一个赛季，双方同时结分；整批通过才输出。无网络、存档或奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅用于本人离线录像。SHA 只核对一致性，不能证明来源或玩家身份。
 */
package org.jfzr.pvp.arena;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jfzr.pvp.arena.PracticeRating.Game;
import org.jfzr.pvp.arena.PracticeRating.Result;

public final class PracticeSeason {
  private static final int FRAMES = 90 * 60;
  private static final int MAX_GAMES = 256;
  private static final int MARKER = 0x50534c31;
  private final Set<String> finished = new HashSet<>();
  private final Map<Long, PracticeRating> ratings = new HashMap<>();

  private record Verdict(
      long first, long second, int hpA, int hpB, String digest, PracticeStyle left, PracticeStyle right) {}

  private static MessageDigest sha() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 is required", unavailable);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new IllegalArgumentException(message);
    }
  }

  private static Verdict replay(DataInputStream source, boolean style) throws IOException {
    long first = source.readLong();
    long second = source.readLong();
    int ticks = source.readInt();
    require(ticks == FRAMES, "season needs a full ninety-second input track");
    byte[] expected = new byte[32];
    source.readFully(expected);
    DuelTimeline room = new DuelTimeline(first, second);
    PracticeStyle left = null;
    PracticeStyle right = null;
    if (style) {
      left = new PracticeStyle();
      right = new PracticeStyle();
    }
    MessageDigest series = sha();
    MessageDigest single = sha();
    byte[] frame = new byte[DuelTimeline.BYTES];
    for (int tick = 1; tick <= ticks; tick++) {
      require(room.advance(source.readInt(), source.readInt()), "invalid input or tick");
      require(room.snapshot(frame, 0) == frame.length, "short frame");
      series.update(single.digest(frame));
      if (style) {
        room.observeStyle(left, right);
      }
    }
    byte[] digest = series.digest();
    require(MessageDigest.isEqual(digest, expected), "the two implementations diverged");
    return new Verdict(first, second, room.health(first), room.health(second),
        HexFormat.of().formatHex(digest), left, right);
  }

  private static Result result(int ours, int theirs) {
    if (ours == theirs) {
      return Result.DRAW;
    }
    return ours > theirs ? Result.WIN : Result.LOSS;
  }

  private static void append(StringBuilder line, long id, int hp, PracticeRating score) {
    line.append('\t').append(id).append('\t').append(hp).append('\t').append(score.points());
    line.append('\t').append(score.deviation()).append('\t').append(score.volatility());
  }

  private void settle(Verdict game, StringBuilder lines) {
    require(finished.add(game.digest), "duplicate corrected replay");
    PracticeRating first = ratings.getOrDefault(game.first, PracticeRating.initial());
    PracticeRating second = ratings.getOrDefault(game.second, PracticeRating.initial());
    PracticeRating left = first.period(List.of(new Game(second, result(game.hpA, game.hpB))));
    PracticeRating right = second.period(List.of(new Game(first, result(game.hpB, game.hpA))));
    ratings.put(game.first, left);
    ratings.put(game.second, right);
    lines.append(game.digest);
    append(lines, game.first, game.hpA, left);
    append(lines, game.second, game.hpB, right);
    if (game.left != null && game.right != null) {
      lines.append('\t').append(game.left.report());
      lines.append('\t').append(game.right.report());
    }
    lines.append('\n');
  }

  public static void main(String[] args) throws IOException {
    if (args.length == 3 && "--adaptive".equals(args[0])) {
      AdaptivePractice.run(args[1], args[2]);
      return;
    }
    boolean style = args.length == 1 && "--style-director".equals(args[0]);
    require(args.length == 0 || style, "binary input is read from stdin");
    DataInputStream source = new DataInputStream(new BufferedInputStream(System.in));
    require(source.readInt() == MARKER, "bad season header");
    int games = source.readInt();
    require(0 < games && games <= MAX_GAMES, "invalid season size");
    PracticeSeason season = new PracticeSeason();
    StringBuilder lines = new StringBuilder();
    for (int i = 0; i < games; i++) {
      season.settle(replay(source, style), lines);
    }
    require(source.read() < 0, "unread season data");
    System.out.print(lines);
  }
}
