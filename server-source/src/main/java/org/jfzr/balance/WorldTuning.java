package org.jfzr.balance;
import java.util.Properties;

/** Immutable settings for a single server instance (no cross-world process globals). */
public record WorldTuning(int novice, int rising, int veteran, int endgame, int smartPercent,
                          int pityLimit, int mainPercent, int sidePercent) {
  public static final WorldTuning DEFAULT = new WorldTuning(60,48,44,48,75,12,15,6);
  public WorldTuning {
    for (int n : new int[]{novice,rising,veteran,endgame}) if(n<16||n>200) throw new IllegalArgumentException("kills per level: 16..200");
    if(smartPercent<50||smartPercent>95||pityLimit<3||pityLimit>100||mainPercent<0||mainPercent>40||sidePercent<0||sidePercent>30)
      throw new IllegalArgumentException("Invalid solo world tuning");
  }
  public int kills(int level){return level<=15?novice:level<=35?rising:level<=55?veteran:endgame;}
  public static WorldTuning from(Properties p){
    return new WorldTuning(v(p,"xp.kills.1-15",60),v(p,"xp.kills.16-35",48),v(p,"xp.kills.36-55",44),v(p,"xp.kills.56-cap",48),
          v(p,"loot.smart-percent",75),v(p,"loot.pity-limit",12),v(p,"xp.main-percent",15),v(p,"xp.side-percent",6));
  }
  private static int v(Properties p,String k,int d){
    String key="singleplayer.rebalance."+k;
    return Integer.parseInt(System.getProperty(key,p.getProperty(key,Integer.toString(d))).trim());
  }
}
