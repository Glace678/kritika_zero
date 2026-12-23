import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.RawLzmaCodec;

/** Separate disposable-world fixture helper, never packaged into server.jar. */
public final class Phase4LocalChecks {
  public static void main(String[] args) throws Exception {
    if (args.length == 1 && "catalog-values".equals(args[0])) {
      catalogValues();
      return;
    }
    if (!args[0].equals("account-option")) {
      localFixture(args);
      return;
    }
    if (args.length != 3) {
      throw new IllegalArgumentException("Invalid account option fixture");
    }

    byte[] options =
        LoginProtocolCodec.accountOption(
            Long.parseLong(args[1]),
            args[2],
            false,
            0,
            RawLzmaCodec.compressor(new RawLzmaCodec.Properties(3, 0, 2, 16384)));
    // The native update omits the downlink-only reset and policy fields.
    System.out.print(
        new String(
            Base64.getEncoder().encode(Arrays.copyOf(options, options.length - 5)),
            StandardCharsets.US_ASCII));
  }

  private static void catalogValues() {
    String date = "2028-02-29";
    long midnight = org.jfzr.protocol.CashProductCodec.salePeriodFromDb(null, date + " 00:00:00");
    long expected = java.time.temporal.ChronoUnit.MICROS.between(
        org.jfzr.feature.FeatureConfig.MEMBERSHIP_EPOCH, java.time.LocalDate.parse(date).atStartOfDay());
    if (midnight != expected || org.jfzr.protocol.CashProductCodec.salePeriodFromDb(date, "  ") != expected
        || org.jfzr.protocol.CashProductCodec.salePeriodFromDb("2028-01-01", date) != expected) {
      throw new AssertionError("Date-only period, override, or leap day did not resolve to midnight");
    }
    long absent = org.jfzr.protocol.CashProductCodec.SALE_PERIOD_NONE;
    if (org.jfzr.protocol.CashProductCodec.salePeriodFromDb(null, null) != absent
        || org.jfzr.protocol.CashProductCodec.salePeriodFromDb(null, "2028-02-30") != absent) {
      throw new AssertionError("Malformed or absent sale period");
    }
    byte[] name = {2, 0, 65, 0, 0, 0};
    if (!"A".equals(org.jfzr.protocol.PlayerManagement.readLeadingWString(name))
        || org.jfzr.protocol.PlayerManagement.readLeadingWString(new byte[] {4, 0, 65, 0}) != null
        || org.jfzr.protocol.PlayerManagement.readLeadingWString(null) != null) {
      throw new AssertionError("Bounded UTF-16 player name");
    }
    System.out.println("PASS: date-only, precedence, leap day, malformed date, UTF-16 bounds");
  }

  private static void localFixture(String[] args) throws Exception {
    if (args.length != 5) {
      throw new IllegalArgumentException("Expected an isolated test DB");
    }

    var dbPath = java.nio.file.Path.of(args[1]).toRealPath();
    if (!dbPath.getFileName().toString().equals("test-only.db")
        || java.nio.file.Files.isSymbolicLink(java.nio.file.Path.of(args[1]))) {
      throw new IllegalArgumentException("Use a fresh test-only.db");
    }
    var cfg = new java.util.Properties();
    cfg.setProperty("singleplayer.rebalance.enabled", "true");
    try (var db =
        new org.jfzr.data.Database(dbPath.toString(), org.jfzr.balance.SoloBalance.from(cfg))) {
      long id = Long.parseLong(args[3]);
      int lvl;
      String className;
      try (var connection = db.open();
          var findGameCharacter =
              connection.prepareStatement(
                  """
                SELECT ch.level,cl.Id FROM game_character ch JOIN account a ON a.id=ch.account_id
                JOIN ClassInfo cl ON CAST(cl.ClassType AS INTEGER)=ch.class_id WHERE ch.id=?
                  AND a.login IN('p4_local_fixture_a','p4_local_fixture_b') ORDER BY cl.row_id LIMIT 1
                """)) {
        findGameCharacter.setLong(1, id);
        try (var row = findGameCharacter.executeQuery()) {
          if (!row.next()) {
            throw new IllegalArgumentException("Synthetic role not found");
          }

          lvl = row.getInt(1);
          className = row.getString(2);
        }
      }
      switch (args[0]) {
        case "calc" -> {
          var gear = new org.jfzr.data.dao.EquipmentDao(db, args[2]).snapshot(id);
          var result =
              new org.jfzr.game.PlayerStatusCalculator(db, args[2]).calculate(className, lvl, gear);
          System.out.print(result.values().getOrDefault(args[4], 0.0));
        }
        case "clock" -> {
          var rules = org.jfzr.feature.DailyMissionRules.load(java.nio.file.Path.of(args[2]));
          var first =
              java.time.Clock.fixed(
                  java.time.Instant.parse("2026-07-15T21:59:59Z"), java.time.ZoneOffset.UTC);
          var last =
              java.time.Clock.fixed(
                  java.time.Instant.parse("2026-07-15T22:00:00Z"), java.time.ZoneOffset.UTC);
          var service1 = new org.jfzr.feature.DailyMissionService(db, rules, first);
          var service2 = new org.jfzr.feature.DailyMissionService(db, rules, last);
          if (!service1.currentDay().plusDays(1).equals(service2.currentDay())) {
            throw new AssertionError("Local daily window only changes at 06:00");
          }
          System.out.print("06:00 rollover verified");
        }
        case "system-mail" -> {
          var service = new org.jfzr.economy.MailService(db);
          long first = service.deliver(id, "local-fixture-event", "本地测试", "没有发送给外部用户", 3, "", 0);
          long again = service.deliver(id, "local-fixture-event", "本地测试", "没有发送给外部用户", 3, "", 0);
          if (first <= 0 || again != first) {
            throw new AssertionError("System mail duplication");
          }

          try {
            service.deliver(id, "local-fixture-event", "本地测试", "没有发送给外部用户", 4, "", 0);
            throw new AssertionError("An existing receipt cannot be rewritten");
          } catch (IllegalArgumentException expected) {
          }
          System.out.print("idempotent system mail");
        }
        default -> throw new IllegalArgumentException("Unknown local fixture mode");
      }
    }
  }
}
