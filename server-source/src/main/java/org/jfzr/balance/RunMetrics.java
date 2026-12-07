package org.jfzr.balance;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** Room-owned counters. Timings come from the server, never from a client-supplied grade. */
public final class RunMetrics {
  public record Weights(double chain,double simultaneous) {
    private static final Pattern EXPRESSION=Pattern.compile("(?s)function\\s+CalculateScore\\s*\\(\\s*avgChainkill\\s*,\\s*avgMultikill\\s*\\)\\s*return\\s+avgChainkill\\s*\\*\\s*([0-9]+(?:\\.[0-9]+)?)\\s*\\+\\s*avgMultikill\\s*\\*\\s*([0-9]+(?:\\.[0-9]+)?)\\s*;?\\s*end");
    public Weights { if (!Double.isFinite(chain) || !Double.isFinite(simultaneous) || chain<0 || simultaneous<0 || chain+simultaneous<=0) throw new IllegalArgumentException("Invalid score weights"); }
    public static Weights load(Path root) {
      try {
        var text=Files.readString(root.resolve("Common/Script/Formula/ScoreFomula.lua"),StandardCharsets.ISO_8859_1);
        var m=EXPRESSION.matcher(text); if (!m.find()) throw new IllegalArgumentException("Unsupported CalculateScore expression; refusing to invent weights");
        return new Weights(Double.parseDouble(m.group(1)),Double.parseDouble(m.group(2)));
      } catch(java.io.IOException e) { throw new IllegalStateException("Cannot load local score formula",e); }
    }
  }
  public record Snapshot(long kills,long hitsTaken,long deaths,long score,String tier,String nativeRank) {}
  private long kills,hits,deaths,chainGroups,multiGroups,lastKill;
  public synchronized void reset(){kills=hits=deaths=chainGroups=multiGroups=lastKill=0;}
  public synchronized void kill(long now) {
    if(kills==0 || now-lastKill>3_000_000_000L) chainGroups++;
    if(kills==0 || now-lastKill>350_000_000L) multiGroups++;
    kills++;lastKill=now;
  }
  public synchronized long deathCount(){ return deaths; }
  public synchronized void hitTaken(boolean died) {hits++;if(died)deaths++;}
  public synchronized Snapshot snapshot(Weights w) {
    double chain=kills==0?0:(double)kills/chainGroups, simultaneous=kills==0?0:(double)kills/multiGroups;
    long score=Math.max(0,Math.round(chain*w.chain()+simultaneous*w.simultaneous()));
    // The dated native table tops out at SS. SSS is an economy tier only, not an unsupported wire string.
    String tier=score>=180?"SSS":score>=110?"SS":score>=80?"S":score>=62?"A":"B";
    return new Snapshot(kills,hits,deaths,score,tier,"SSS".equals(tier)?"SS":tier);
  }
}
