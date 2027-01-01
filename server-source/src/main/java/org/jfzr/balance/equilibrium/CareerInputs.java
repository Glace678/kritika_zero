// 【模块职责】将职业生涯离线场景整理为等级区间、奖励和装备样本。
// 【上游入口与下游输出】EconomyWorkbench 读取两份 TSV；EconomyPlan 与 CareerMonteCarlo 消费类型化快照。
// 【线程模型与不变量】输入快照不连接存档；金按原生单位、时长按场景秒数。
// 【安全修改指南（供人类与轻量 AI 阅读）】改区间需检查四段是否连续到 Lv70，不以脚本秒数代替实机时间。

package org.jfzr.balance.equilibrium;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Typed input snapshot for the advisory career model. Gold is in native units; timing is
 * stated scenario seconds. Reading two TSV files never connects this JVM to a live save.
 */
public record CareerInputs(List<Clear> route, List<Gear> equipment) {
    public static final int BRACKETS = 4;
    public static final int TERMINAL_LEVEL = 70;
    private static final int[] MILESTONES = {15, 35, 55, TERMINAL_LEVEL};

    public record Clear(int start, int end, String stage, int stageLevel, long xp, int low, int high,
                        double cardChance, int draws, int bonus, int stones, int seconds) {
        public Clear {
            if (start < 1 || end < start || end > TERMINAL_LEVEL || stage == null || stage.isBlank()
                || stageLevel < 1 || xp < 0 || low < 0 || high < low || high == Integer.MAX_VALUE
                || !Double.isFinite(cardChance) || cardChance < 0 || cardChance > 1 || draws < 1
                || draws > 16 || bonus < 0 || stones < 0 || seconds <= 0) {
                throw new IllegalArgumentException("Invalid clear input " + stage);
            }
        }

        public int band() {
            return bandOf(start);
        }

        public double goldAt(int nativeCardValue) {
            return bonus + draws * cardChance * nativeCardValue;
        }

        public double expectedGold() {
            return 0.5 * (goldAt(low) + goldAt(high));
        }
    }

    public record Gear(int level, int target, String grade, String item, int catalogSamples, int salvageGold,
                       int repairFixtureGold, int salvageStones) {
        public Gear {
            if (level < 1 || level > TERMINAL_LEVEL || target < 1 || target > EnhancementChain.TARGET_LEVEL
                || grade == null || grade.isBlank() || item == null || item.isBlank()
                || catalogSamples < 1 || salvageGold < 0 || repairFixtureGold < 0 || salvageStones < 0) {
                throw new IllegalArgumentException("Invalid gear input " + item);
            }
        }
    }

    public CareerInputs {
        if (route == null || equipment == null) {
            throw new IllegalArgumentException("Route and equipment lists must be non-null");
        }
        for (Clear clear : route) {
            if (clear == null) {
                throw new IllegalArgumentException("Route entries must be non-null");
            }
        }
        for (Gear gear : equipment) {
            if (gear == null) {
                throw new IllegalArgumentException("Equipment entries must be non-null");
            }
        }
        route = List.copyOf(route);
        equipment = List.copyOf(equipment);
        validateRoute(route);
        validateEquipment(equipment);
    }

    private static void validateRoute(List<Clear> route) {
        if (route.isEmpty()) {
            throw new IllegalArgumentException("Empty progression route");
        }
        int currentLevel = 1;
        for (Clear clear : route) {
            if (currentLevel != clear.start() || clear.end() > currentLevel && clear.xp() < 1) {
                throw new IllegalArgumentException("Broken progression ledger at " + clear.stage());
            }
            currentLevel = clear.end();
        }
        if (currentLevel != TERMINAL_LEVEL) {
            throw new IllegalArgumentException("Route never reaches level " + TERMINAL_LEVEL);
        }
    }

    private static void validateEquipment(List<Gear> equipment) {
        if (equipment.size() != BRACKETS) {
            throw new IllegalArgumentException("One gear anchor per band required");
        }
        for (int band = 0; band < BRACKETS; band++) {
            if (equipment.get(band).level() != MILESTONES[band]) {
                throw new IllegalArgumentException("Gear anchors must equal the band milestones");
            }
        }
    }

    public static int bandOf(int level) {
        if (level < 1) {
            throw new IllegalArgumentException("Level outside modeled route: " + level);
        }
        for (int band = 0; band < MILESTONES.length; band++) {
            if (level <= MILESTONES[band]) {
                return band;
            }
        }
        throw new IllegalArgumentException("Level outside modeled route: " + level);
    }

    public static CareerInputs read(Path directory) throws IOException {
        List<Clear> route = new ArrayList<>();
        List<Gear> gear = new ArrayList<>();
        try (BufferedReader rows = Files.newBufferedReader(directory.resolve("route.tsv"))) {
            String expected = "level\tachieved\tstage\tstageLevel\txp\tlow\thigh\tprobability"
                + "\tdraws\tbonus\tstones\tseconds";
            if (!expected.equals(rows.readLine())) {
                throw new IllegalArgumentException("Unrecognized route TSV header");
            }
            for (String line = rows.readLine(); line != null; line = rows.readLine()) {
                route.add(parseClear(line.split("\t", -1)));
            }
        }
        try (BufferedReader rows = Files.newBufferedReader(directory.resolve("gear.tsv"))) {
            String expected = "itemLevel\ttarget\tgrade\titem\tsamples\tsalvageGold"
                + "\trepairFixtureGold\tsalvageStones";
            if (!expected.equals(rows.readLine())) {
                throw new IllegalArgumentException("Unrecognized gear TSV header");
            }
            for (String line = rows.readLine(); line != null; line = rows.readLine()) {
                gear.add(parseGear(line.split("\t", -1)));
            }
        }
        return new CareerInputs(route, gear);
    }

    private static Clear parseClear(String[] columns) {
        if (columns.length != 12) {
            throw new IllegalArgumentException("Malformed clear input");
        }
        return new Clear(integer(columns, 0), integer(columns, 1), columns[2], integer(columns, 3),
            Long.parseLong(columns[4]), integer(columns, 5), integer(columns, 6), Double.parseDouble(columns[7]),
            integer(columns, 8), integer(columns, 9), integer(columns, 10), integer(columns, 11));
    }

    private static Gear parseGear(String[] columns) {
        if (columns.length != 8) {
            throw new IllegalArgumentException("Malformed gear input");
        }
        return new Gear(integer(columns, 0), integer(columns, 1), columns[2], columns[3], integer(columns, 4),
            integer(columns, 5), integer(columns, 6), integer(columns, 7));
    }

    private static int integer(String[] columns, int index) {
        return Integer.parseInt(columns[index]);
    }

    public List<Clear> clearsInBand(int band) {
        return route.stream().filter(clear -> clear.band() == band).toList();
    }
}
