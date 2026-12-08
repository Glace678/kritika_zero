package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.RewardInventory;

/** Local authoritatively-counted daily missions; never accept a reported completion as a gameplay event. */
public final class DailyMissionService {
    private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
    private final Database db;
    private final DailyMissionRules rules;
    private final Clock clock;

    public DailyMissionService(Database db, DailyMissionRules rules, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.rules = Objects.requireNonNull(rules);
        this.clock = Objects.requireNonNull(clock);
    }

    public LocalDate currentDay() { return clock.instant().atZone(SERVER_ZONE).minusHours(6).toLocalDate(); }

    public record Claimed(boolean granted, long gold, CharacterProgressionDao.Change experience,
                          List<FeatureDb.InventoryChange> items) {}

    public record State(String id, boolean completable, Map<String, Integer> remaining) {}
    public boolean isOnce(String id) {
        var rule = rules.rules().get(id);
        return rule != null && rule.period() == DailyMissionRules.Period.ONCE;
    }

    public List<State> acceptOnce(long owner, List<String> requests) throws SQLException {
        requireEnabled();
        if (requests.size() > 128) throw new IllegalArgumentException("Too many daily missions");
        var day = currentDay();
        var accepted = new ArrayList<State>();
        try (var c = db.open(); var txn = new WriteTxn(c)) {
            int level = level(c, owner);
            for (String id : requests) {
                if (!isOnce(id)) continue;
                var rule = requireRule(id);
                if (level < rule.minLevel() || level > rule.maxLevel()
                    || !rule.days().isEmpty() && !rule.days().contains(day.getDayOfWeek())
                    || !rule.prerequisite().isBlank() && !completionExists(c, owner, rule.prerequisite())) continue;
                var period = key(day, rule);
                if (isClaimed(c, owner, id, period)) continue;
                change(c, """
                    INSERT INTO p4_daily_mission(owner,mission,period,accepted_at) VALUES(?,?,?,?)
                    ON CONFLICT(owner,mission,period) DO NOTHING
                    """, owner, rule.id(), period, clock.instant().getEpochSecond());
                var remaining = new java.util.TreeMap<>(rule.targets());
                try (var q = c.prepareStatement("""
                    SELECT target,count FROM p4_daily_counter WHERE owner=? AND mission=? AND period=?
                    """)) {
                    q.setLong(1, owner); q.setString(2, id); q.setString(3, period);
                    try (var rows = q.executeQuery()) {
                        while (rows.next()) remaining.computeIfPresent(rows.getString(1),
                            (ignored, needed) -> Math.max(0, needed - rowsInt(rows)));
                    }
                }
                accepted.add(new State(id, complete(c, owner, rule, period, level), Map.copyOf(remaining)));
            }
            txn.commit();
        }
        return List.copyOf(accepted);
    }

    private static int rowsInt(java.sql.ResultSet row) {
        try {
            return row.getInt(2);
        } catch (SQLException error) {
            throw new IllegalStateException("Unreadable daily mission counter", error);
        }
    }

    public boolean accept(long owner, String id) throws SQLException {
        requireEnabled();
        var rule = requireRule(id);
        var day = currentDay();
        try (var c = db.open(); var txn = new WriteTxn(c)) {
            int level = level(c, owner);
            if (level < rule.minLevel() || level > rule.maxLevel()
                || !rule.days().isEmpty() && !rule.days().contains(day.getDayOfWeek())) {
                throw new IllegalArgumentException("Daily mission is not available");
            }
            if (!rule.prerequisite().isBlank() && !completionExists(c, owner, rule.prerequisite())) {
                throw new IllegalArgumentException("Daily mission prerequisite is not complete");
            }
            int result = change(c, """
                INSERT INTO p4_daily_mission(owner,mission,period,accepted_at) VALUES(?,?,?,?)
                ON CONFLICT(owner,mission,period) DO NOTHING
                """, owner, rule.id(), key(day, rule), clock.instant().getEpochSecond());
            txn.commit();
            return result == 1;
        }
    }

    /** eventId is allocated from a durable server observation, never supplied by a player's packet. */
    public void record(long owner, String eventId, DailyMissionRules.Event kind, String subject) throws SQLException {
        requireEnabled();
        P4Sdb.id(eventId);
        if (!"*".equals(subject)) P4Sdb.id(subject);
        var day = currentDay();
        try (var c = db.open(); var txn = new WriteTxn(c)) {
            var eligible = new ArrayList<DailyMissionRules.Rule>();
            for (DailyMissionRules.Rule rule : rules.rules().values()) {
                if (rule.event() != kind || !(rule.targets().containsKey("*") || rule.targets().containsKey(subject))) continue;
                if (unclaimed(c, owner, rule.id(), key(day, rule))) eligible.add(rule);
            }
            if (!eligible.isEmpty() && change(c, """
                INSERT INTO p4_daily_evidence(owner,event_id) VALUES(?,?) ON CONFLICT(owner,event_id) DO NOTHING
                """, owner, eventId) == 1) {
                for (var rule : eligible) {
                    String target = rule.targets().containsKey(subject) ? subject : "*";
                    change(c, """
                        INSERT INTO p4_daily_counter(owner,mission,period,target,count) VALUES(?,?,?,?,1)
                        ON CONFLICT(owner,mission,period,target) DO UPDATE SET count=min(count+1,?)
                        """, owner, rule.id(), key(day, rule), target, rule.targets().get(target));
                }
            }
            txn.commit();
        }
    }

    public Claimed claim(long owner, String id) throws Exception {
        requireEnabled();
        var rule = requireRule(id);
        String period = key(currentDay(), rule);
        try (var c = db.open(); var txn = new WriteTxn(c)) {
            int level = level(c, owner);
            if (isClaimed(c, owner, id, period)) {
                txn.commit();
                return new Claimed(false, -1, null, List.of());
            }
            if (!unclaimed(c, owner, id, period) || !complete(c, owner, rule, period, level)) {
                throw new IllegalArgumentException("Daily mission is not claimable");
            }
            var reward = rule.reward();
            var grants = new ArrayList<FeatureDb.InventoryChange>();
            for (var entry : reward.items().entrySet()) {
                grants.addAll(RewardInventory.give(c, owner, entry.getKey(), entry.getValue()));
            }
            long gold = wallet(c, owner, reward.gold());
            CharacterProgressionDao.Change xp = reward.xp() == 0 ? null
                : CharacterProgressionDao.grant(c, owner, "p4-daily:" + period + ":" + id, reward.xp(), "DAILY_TODO");
            if (change(c, """
                UPDATE p4_daily_mission SET claimed_at=?,points=? WHERE owner=? AND mission=? AND period=?
                AND claimed_at IS NULL
                """, clock.instant().getEpochSecond(), reward.points(), owner, id, period) != 1) {
                throw new SQLException("Daily claim state changed");
            }
            txn.commit();
            return new Claimed(true, gold, xp, List.copyOf(grants));
        }
    }

    private boolean complete(Connection c, long owner, DailyMissionRules.Rule rule, String key, int level) throws SQLException {
        if (rule.event() == null) return level >= rule.completeLevel() && level <= rule.completeMaxLevel();
        try (var q = c.prepareStatement("""
            SELECT target,count FROM p4_daily_counter WHERE owner=? AND mission=? AND period=?
            """)) {
            q.setLong(1, owner);
            q.setString(2, rule.id());
            q.setString(3, key);
            try (var rows = q.executeQuery()) {
                while (rows.next()) {
                    Integer need = rule.targets().get(rows.getString(1));
                    if (need != null && rows.getInt(2) >= need) return true;
                }
                return false;
            }
        }
    }

    private static long wallet(Connection c, long owner, int gain) throws SQLException {
        try (var q = c.prepareStatement("""
            UPDATE game_character SET gold=gold+? WHERE id=? AND delete_at IS NULL AND gold BETWEEN 0 AND ?
            RETURNING gold
            """)) {
            q.setInt(1, gain);
            q.setLong(2, owner);
            q.setInt(3, Integer.MAX_VALUE - gain);
            try (var row = q.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("Wallet cannot accept daily reward");
                return row.getLong(1);
            }
        }
    }

    public Map<String, Integer> points(long owner) throws SQLException {
        LocalDate day = currentDay();
        LocalDate week = day.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.THURSDAY));
        try (var c = db.open(); var q = c.prepareStatement("""
            SELECT coalesce(sum(CASE WHEN claimed_at>=? THEN points ELSE 0 END),0),coalesce(sum(points),0)
            FROM p4_daily_mission WHERE owner=? AND claimed_at>=? AND claimed_at<?
            """)) {
            q.setLong(1, dailyBoundary(day));
            q.setLong(2, owner);
            q.setLong(3, dailyBoundary(week));
            q.setLong(4, dailyBoundary(day.plusDays(1)));
            try (var row = q.executeQuery()) {
                row.next();
                return Map.of("DayPoint", Math.min(5, row.getInt(1)), "WeekPoint", Math.min(7, row.getInt(2)));
            }
        }
    }

    private static long dailyBoundary(LocalDate day) {
        return day.atTime(6, 0).atZone(SERVER_ZONE).toEpochSecond();
    }

    private static int level(Connection c, long owner) throws SQLException {
        if (owner <= 0) throw new IllegalArgumentException("No selected character");
        try (var q = c.prepareStatement("SELECT level FROM game_character WHERE id=? AND delete_at IS NULL")) {
            q.setLong(1, owner);
            try (var row = q.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("No active character");
                return row.getInt(1);
            }
        }
    }

    private static boolean completionExists(Connection c, long owner, String id) throws SQLException {
        return exists(c, "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND claimed_at IS NOT NULL", owner, id);
    }

    private static boolean unclaimed(Connection c, long owner, String id, String key) throws SQLException {
        return exists(c, "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND period=? AND claimed_at IS NULL",
            owner, id, key);
    }

    private static boolean isClaimed(Connection c, long owner, String id, String key) throws SQLException {
        return exists(c, "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND period=? AND claimed_at IS NOT NULL",
            owner, id, key);
    }

    static boolean exists(Connection c, String sql, Object... args) throws SQLException {
        try (var q = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            try (var rows = q.executeQuery()) { return rows.next(); }
        }
    }

    static int change(Connection c, String sql, Object... args) throws SQLException {
        try (var q = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            return q.executeUpdate();
        }
    }

    private static String key(LocalDate day, DailyMissionRules.Rule rule) {
        return rule.period() == DailyMissionRules.Period.ONCE ? "ONCE" : day.toString();
    }

    private DailyMissionRules.Rule requireRule(String id) {
        var rule = rules.rules().get(id);
        if (rule == null) throw new IllegalArgumentException("Unsupported local daily mission");
        return rule;
    }

    private void requireEnabled() {
        if (!db.solo().enabled()) throw new IllegalArgumentException("Local daily missions are disabled");
    }
}
