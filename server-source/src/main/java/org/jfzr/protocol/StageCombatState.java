package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.Set;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.jfzr.config.ServerConfig;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.data.Database;
import java.nio.file.Path;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Mutable state for one dungeon room. Live callers obtain it from their own Session. */
public final class StageCombatState {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);
  private static final int HASH16_SERIALS = 9281;
  private static final int HASH16_LAST_ATTACKED = 25058;
  private static final int CONTAINER_TYPE_HASH = 14652;
  public static final int HIT_MAGIC = 960267203;
  private static final int HIT_REC = 109;
  private static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("jfzr.combat", "true"));
  private static final double MONSTER_MAX_HP = Double.parseDouble(System.getProperty("jfzr.combatMonsterMaxHp", "100"));
  private static final boolean SHOW_UI = !"false".equalsIgnoreCase(System.getProperty("jfzr.combatShowUi", "true"));
  private static final long CHANGE_HP_INFO_HASH = Long.parseLong(System.getProperty("jfzr.combatChangeHpInfoHash", "-1"));
  private static final boolean HP_AS_INT = "i64".equalsIgnoreCase(System.getProperty("jfzr.combatHpEncoding", "i64"));
  private volatile int playerSerial;
  private final Map<Integer, String> MONSTER_SERIALS = new ConcurrentHashMap<>();
  private final Map<Integer, Double> MONSTER_MAX_HP_MAP = new ConcurrentHashMap<>();
  private final Map<Integer, String> PENDING_ALIVE = new ConcurrentHashMap<>();
  private final Map<Integer, Integer> SERIAL_REGIDX = new ConcurrentHashMap<>();
  private final Map<Integer, Boolean> DESTROYED = new ConcurrentHashMap<>();
  private final Map<Integer, Boolean> SECTOR_ALIVE = new ConcurrentHashMap<>();
  private final Map<String, Integer> SECTOR_KIND_COUNT = new ConcurrentHashMap<>();
  private final AtomicInteger SECTOR_CLASSIFIED = new AtomicInteger();
  private final AtomicReference<String> FALLBACK_SECTOR = new AtomicReference<>("Sector01");
  private volatile boolean sectorCleared;
  private volatile int bossSerial;
  private volatile boolean settleSent;
  private volatile boolean settlementRequested;
  private volatile boolean bossDead;
  public static final int WARP_GATE_RESULT = Integer.getInteger("jfzr.warpGateResult", 0);
  private static final int[][] WAVE_INDICES = new int[][]{{10, 11, 12}, {13, 14}, {15, 16, 17, 18, 19}};
  private static final double[] WAVE0_RATES = new double[]{0.4, 0.3, 0.3};
  private final AtomicInteger WAVE_SERIAL = new AtomicInteger(Integer.getInteger("jfzr.waveSerialStart", 505800));
  private final Map<Integer, byte[]> WAVE_LAST_BODIES = new ConcurrentHashMap<>();
  private volatile byte[] WAVE_LAST_F8EC;
  private volatile int WAVE_LAST_PLAYER = 494673;
  private final AtomicInteger WAVE_SERIAL_SEQ = new AtomicInteger(Integer.getInteger("jfzr.waveSerialStart", 505800));
  private final Set<Integer> WAVE_SPAWNED = ConcurrentHashMap.newKeySet();

  private final org.jfzr.combat.SkillCast casts=new org.jfzr.combat.SkillCast();
  private final org.jfzr.combat.EncounterGeometry geometry=new org.jfzr.combat.EncounterGeometry();
  private final org.jfzr.combat.CombatModifiers modifiers=new org.jfzr.combat.CombatModifiers();
  private Database combatDb;private Path combatResources;
  private org.jfzr.combat.ChaosTower tower;
  public synchronized org.jfzr.combat.ChaosTower tower(){return tower;}
  public synchronized void tower(org.jfzr.combat.ChaosTower t){tower=t;}
  public synchronized void claimTowerBuff(byte[] body){if(towerMayAdvance()&&body!=null&&(body.length==0||body.length==3))tower.claim(modifiers,System.nanoTime());}
  public synchronized boolean towerMayAdvance(){return tower!=null&&sectorCleared&&SECTOR_ALIVE.isEmpty()&&!settleSent;}
  public synchronized boolean towerWaveDue(){return tower!=null&&tower.hasWave()&&SECTOR_CLASSIFIED.get()>0&&SECTOR_ALIVE.isEmpty()&&!sectorCleared;}
  private final org.jfzr.physics.ServerPhysicsWorld physics=org.jfzr.physics.ServerPhysicsWorld.configured();
  public org.jfzr.physics.ServerPhysicsWorld physics(){return physics;}
  public synchronized void observeMotion(Session s,Packet p){
    long now=System.nanoTime();
    geometry.observe(s,p,now);
    if (!physics.enabled()) return;
    var point=geometry.acceptedPosition(now);
    if (point!=null && combatDb!=null) {
      var sector=org.jfzr.physics.StagePreloadCache.get(combatDb).get(s.currentStage(),sectorOf(s));
      if (sector!=null) physics.observe(s.playerSerial(),sector.map(),point,now);
      else physics.remove(s.playerSerial());
    }
  }
  public synchronized boolean useSkill(Session s,byte[] body){
    return combatDb!=null&&casts.start(combatDb,combatResources,s,body,System.nanoTime());
  }
  public synchronized void statusEffect(String source,Map<String,Double> deltas,long expires){modifiers.put(source,deltas,expires);}
  private final org.jfzr.combat.ToughnessEngine toughness = new org.jfzr.combat.ToughnessEngine();
  public org.jfzr.combat.ToughnessEngine toughness(){return toughness;}
  private NpcCombatStatsResolver formulas;
  private DamageFormulaEngine damageEngine;
  private final Map<Long,org.jfzr.fairplay.FairPlayEnforcementEngine> integrity=new java.util.HashMap<>();
  private static final boolean CHECK_DAMAGE=Boolean.getBoolean("jfzr.p9.checkDamage");
  private org.jfzr.feature.SoloRaidDirector.Rule soloRaid;
  private long raidStarted;
  private String boundRun, boundStage;
  private int roleLevel, boundDifficulty;
  private record Opponent(String npcId, NpcCombatStatsResolver.Stats stats) {}
  private final Map<Integer,Opponent> opponents = new java.util.HashMap<>();
  private final Map<Integer,Integer> baseSerials = new java.util.HashMap<>();
  private int nextBaseSerial = Integer.getInteger("jfzr.baseNpcSerialStart",900000);
  /** Repeated delivery in one sector is stable; a previous sector/run never regains its serials. */
  public synchronized int baseSerial(int popIndex) {
    if(popIndex<0)throw new IllegalArgumentException("negative PopInfo");
    return baseSerials.computeIfAbsent(popIndex,ignored->{
      if(nextBaseSerial<1 || nextBaseSerial>=0x50000000)throw new IllegalStateException("Room serial range exhausted");
      return nextBaseSerial++;
    });
  }

  /** Called from a validated stage-start or a locally generated first-play entry. */
  public synchronized void bindCombat(Database db, Path resources, Session s, int stageLevel, int level, String difficulty) {
    roleLevel = Math.max(1,level);
    if (formulas != null && java.util.Objects.equals(boundRun,s.dungeonRunId())
        && java.util.Objects.equals(boundStage,s.currentStage()) && boundDifficulty==s.dungeonDifficulty()) return;
    if (physics.enabled()) org.jfzr.physics.StagePreloadCache.get(db);
    combatDb=db;combatResources=resources;casts.reset();modifiers.clear();geometry.reset();physics.clear();
    var balanceProfile = org.jfzr.balance.SingleplayerBalanceProfile.resolve(db.solo());
    toughness.configure(db,resources,tower!=null?"NORMAL":difficulty,balanceProfile);
    geometry.useVerticalTravel(toughness.enabled());
    var data = FormulaTables.load(resources);
    formulas = new NpcCombatStatsResolver(db,data,tower!=null?tower.level():stageLevel,tower!=null?"NORMAL":difficulty,tower!=null,balanceProfile);
    damageEngine = new DamageFormulaEngine(data,balanceProfile);
    soloRaid = db.solo().enabled() && Boolean.getBoolean("jfzr.p9.raid") && tower == null
        && s.currentStage() != null ? org.jfzr.feature.SoloRaidDirector.catalog(resources).get(s.currentStage()) : null;
    raidStarted = System.nanoTime();
    boundRun=s.dungeonRunId();boundStage=s.currentStage();boundDifficulty=s.dungeonDifficulty();
    opponents.clear(); phaseStarted.clear();
  }

  private void bindSpawn(Session s,int serial,String npc,byte[] scene,int hpOffset,int maxHpOffset,int levelOffset) {
    if (s==null || s.villageEntry() || formulas==null || s.isTrialMentor(serial)
        || NpcClassifier.kindOf(npc)!=NpcClassifier.Kind.HOSTILE) return;
    var found=formulas.get(npc);
    if(found.isEmpty())return; // Untyped scenery is not a damageable target.
    var stats=found.get();
    if(stats.actor().stats().getOrDefault("Unhitable",0d)>0)SECTOR_ALIVE.remove(serial);
    if(tower!=null){
      var f=tower.rule();var a=stats.actor();var vals=new java.util.HashMap<>(a.stats());
      vals.computeIfPresent("AttackPower",(k,v)->v*f.attack());vals.put("DamageMinusRate",f.reduction());
      double hp=stats.maxHp()*f.hp();if(!Double.isFinite(hp)||hp>Long.MAX_VALUE)throw new IllegalArgumentException("Tower HP overflow");
      stats=new NpcCombatStatsResolver.Stats(Math.max(1,(long)hp),new DamageFormulaEngine.Actor(tower.level(),false,a.rank(),vals));
    }
    if (soloRaid != null) {
      var a=stats.actor();
      var tuned=new java.util.HashMap<>(a.stats());
      tuned.computeIfPresent("AttackPower",(k,v)->v*soloRaid.attackScale());
      stats=new NpcCombatStatsResolver.Stats(Math.max(1,Math.round(stats.maxHp()*soloRaid.hpScale())),
          new DamageFormulaEngine.Actor(a.level(),false,a.rank(),tuned));
    }
    opponents.put(serial,new Opponent(npc,stats));
    toughness.register(serial,npc,stats);
    // ServerFrameCatalog explicitly excludes both spawn opcodes. sendRaw calls this on the
    // newly synthesized spawn body for THIS room, before encryption and delivery.
    var b=java.nio.ByteBuffer.wrap(scene).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    double remaining=s.combatMonsterHp(serial);
    long shown=remaining<0 ? stats.maxHp() : (long)Math.clamp(remaining,0d,(double)stats.maxHp());
    b.putLong(hpOffset,shown);b.putLong(maxHpOffset,stats.maxHp());
    if(levelOffset>=0)b.putInt(levelOffset,stats.actor().level());
    MONSTER_MAX_HP_MAP.put(serial,(double)stats.maxHp());
  }

  public StageCombatState() {
  }

  public synchronized int playerSerial() {
    return playerSerial;
  }

  public synchronized Map<Integer, String> monsterSerials() {
    return Map.copyOf(MONSTER_SERIALS);
  }

  public synchronized void noteFrame(Session var0, int var1, int var2, byte[] var3) {
    if (var3 != null && var3.length >= 8) {
      switch (var2) {
        case 7641:
          int var14 = readU32(var3, 4);
          if (var14 != 0 && var14 != playerSerial) {
            playerSerial = var14;
            log.info("[combat] \u2605\u8eab\u4efd\u5e27(0x1DD9 \u5e27{}) \u91c7\u5230\u672c\u673a\u73a9\u5bb6 Serial={}", var1, var14);
          }
          break;
        case 27988:
          int var13 = skipFourWstr(var3);
          if (var13 >= 0 && var13 + 72 <= var3.length) {
            int var15 = readU32(var3, var13);
            int var6 = readU32(var3, var13 + 12);
            if (var15 != 0) {
              String var16 = MONSTER_SERIALS.put(var15, "frame#" + var1);
              if (var0 != null) {
                var0.questNpc(var15, npcIdOf(var3));
              }

              registerAlive(var15, npcIdOf(var3));
              if (var0 == null && npcIdOf(var3) != null && npcIdOf(var3).startsWith("GoblinFrontier")) {
                setBossSerial(var15);
              }

              if(var0!=null)geometry.npc(var15,new org.jfzr.combat.EncounterGeometry.Pose(readF32(var3,var13+52),readF32(var3,var13+56),readF32(var3,var13+60),readF32(var3,var13+68)));
              bindSpawn(var0,var15,npcIdOf(var3),var3,var13+16,var13+28,var13+44);
              double[] var8 = null;
              long var17 = readU64(var3, var13 + 28);
              long var18 = readU64(var3, var13 + 16);
              if (var17 > 0L) {
                var8 = new double[]{(double)var18, (double)var17};
              }

              if (var8 == null && var0 == null) var8=npcHp(npcIdOf(var3)); // isolated, table-less legacy probe
              if (var8 != null) {
                MONSTER_MAX_HP_MAP.put(var15, var8[1]);
                log.info(
                  "[combat] \u91c7\u96c6\u5230\u6ce2\u6b21/\u5177\u540d NPC Serial={} npc={} \u7c7b\u578b={} Hp={} MaxHp={} owner={} pos=({},{}) (0x6D54 \u5e27{})",
                  new Object[]{
                    var15,
                    npcIdOf(var3),
                    NpcClassifier.kindOf(npcIdOf(var3)),
                    var8[0],
                    var8[1],
                    var6,
                    readF32(var3, var13 + 52),
                    readF32(var3, var13 + 56),
                    var1
                  }
                );
              } else if (var16 == null) {
                log.info(
                  "[combat] \u91c7\u96c6\u5230\u6ce2\u6b21/\u5177\u540d NPC Serial={} npc={}\uff08Npc SDB \u65e0\u8840\u91cf\uff0c\u7528\u9ed8\u8ba4\uff09owner={} (0x6D54 \u5e27{})",
                  new Object[]{var15, npcIdOf(var3), var6, var1}
                );
              }
            }
          } else {
            log.warn("[combat] 0x6D54 \u5e03\u5c40\u5f02\u5e38 len={}\uff0c\u8df3\u8fc7\u91c7\u96c6", var3.length);
          }
          break;
        case 63236:
          int var4 = readU32(var3, 4);
          if (var4 != 0) {
            long var5 = readU64(var3, 20);
            long var7 = readU64(var3, 28);
            int var9 = readU32(var3, 0);
            SERIAL_REGIDX.put(var4, var9);
            String var10 = var0 == null ? baseNpc(sectorOf(var0), var9) : var0.questNpcId(var4);
            String var11 = MONSTER_SERIALS.put(var4, "frame#" + var1);
            if (var0 == null || !var0.isTrialMentor(var4)) {
              registerAlive(var4, var10);
            }

            if(var0!=null)geometry.base(combatDb,var0,var4,var9);
            bindSpawn(var0,var4,var10,var3,28,20,-1);
            var5 = readU64(var3,20); var7 = readU64(var3,28);
            if (var5 > 0L) {
              MONSTER_MAX_HP_MAP.put(var4, (double)var5);
            }

            if (var11 == null) {
              log.info(
                "[combat] \u91c7\u96c6\u5230\u602a\u7269 Serial={} Hp={} MaxHp={} regIdx={} npc={} \u7c7b\u578b={} (0xF704 \u5e27{})",
                new Object[]{var4, var7, var5, var9, var10, NpcClassifier.kindOf(var10), var1}
              );
            }
          }
      }
    }
  }

  private void registerAlive(int var0, String var1) {
    if (!DESTROYED.containsKey(var0)) {
      NpcClassifier.Kind var2 = NpcClassifier.kindOf(var1);
      if (var2 == NpcClassifier.Kind.UNKNOWN) {
        PENDING_ALIVE.put(var0, var1 == null ? "" : var1);
      } else {
        SECTOR_KIND_COUNT.merge(var2.name(), 1, Integer::sum);
        SECTOR_CLASSIFIED.incrementAndGet();
        if (var2 == NpcClassifier.Kind.HOSTILE) {
          SECTOR_ALIVE.put(var0, Boolean.TRUE);
          log.info("[combat] \u3000\u8ba1\u5165\u6e05\u573a\uff1aserial={} npc={} \u7c7b\u578b=HOSTILE", var0, var1);
        } else {
          log.info(
            "[combat] \u3000\u4e0d\u8ba1\u6e05\u573a\uff1aserial={} npc={} \u7c7b\u578b={}\uff08\u4ec5\u654c\u5bf9\u602a\u8ba1\u5165\u95e8\u5f00\u5224\u5b9a\uff09",
            new Object[]{var0, var1, var2}
          );
        }
      }
    }
  }

  public synchronized int flushPendingAlive(Session var0) {
    if (PENDING_ALIVE.isEmpty()) {
      return 0;
    } else {
      int var1 = 0;

      for (Entry var3 : new ArrayList<>(PENDING_ALIVE.entrySet())) {
        int var4 = (Integer)var3.getKey();
        String var5 = npcForSerial(var0, var4);
        NpcClassifier.Kind var6 = NpcClassifier.kindOf(var5);
        if (var6 != NpcClassifier.Kind.UNKNOWN) {
          PENDING_ALIVE.remove(var4);
          SECTOR_KIND_COUNT.merge(var6.name(), 1, Integer::sum);
          SECTOR_CLASSIFIED.incrementAndGet();
          if (var6 == NpcClassifier.Kind.HOSTILE && !DESTROYED.containsKey(var4)) {
            SECTOR_ALIVE.put(var4, Boolean.TRUE);
          }

          var1++;
        }
      }

      if (var1 > 0) {
        log.info(
          "[combat] \u2605\u5df2\u56de\u586b {} \u53ea\u5f85\u5224\u602a\u7684\u5206\u7c7b\uff08\u654c\u5bf9\u5b58\u6d3b={}\uff09", var1, SECTOR_ALIVE.size()
        );
      }

      return var1;
    }
  }

  private String npcForSerial(Session var0, int var1) {
    if (var0 != null) {
      return var0.questNpcId(var1);
    } else {
      Integer var2 = SERIAL_REGIDX.get(var1);
      return var2 != null ? baseNpc(sectorOf(var0), var2) : null;
    }
  }

  public synchronized Map<String, Integer> sectorKindCount() {
    return Map.copyOf(SECTOR_KIND_COUNT);
  }

  public synchronized int sectorClassified() {
    return SECTOR_CLASSIFIED.get();
  }

  public synchronized int sectorAliveCount() {
    return SECTOR_ALIVE.size();
  }

  public synchronized int pendingAliveCount() {
    return PENDING_ALIVE.size();
  }

  private static String baseNpc(String var0, int var1) {
    if (var0 != null && var1 >= 0) {
      List var2 = NpcClassifier.basePopInfos(var0);
      return var1 < var2.size() ? (String)var2.get(var1) : null;
    } else {
      return null;
    }
  }

  private static int skipFourWstr(byte[] var0) {
    int var1 = 0;

    for (int var2 = 0; var2 < 4; var2++) {
      if (var1 + 2 > var0.length) {
        return -1;
      }

      int var3 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
      if (var3 < 0 || var1 + 2 + var3 * 2 > var0.length) {
        return -1;
      }

      var1 += 2 + var3 * 2;
    }

    return var1;
  }

  private static String npcIdOf(byte[] var0) {
    if (var0 != null && var0.length >= 2) {
      int var1 = var0[0] & 255 | (var0[1] & 255) << 8;
      return var1 > 0 && 2 + var1 * 2 <= var0.length ? new String(var0, 2, var1 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "") : "";
    } else {
      return "";
    }
  }

  private static float readF32(byte[] var0, int var1) {
    return Float.intBitsToFloat(readU32(var0, var1));
  }

  public static double[] npcHp(String var0) {
    long var1 = WaveSpawner.hpOf(var0);
    if (var1 <= 0L) {
      var1 = 270L;
    }

    return new double[]{(double)var1, (double)var1};
  }

  public synchronized int onHitReport(Session var0, byte[] var1, BiConsumer<Integer, byte[]> var2) {
    if (!ENABLED) {
      log.info("[combat] 0xA6B8 \u547d\u4e2d\u4e0a\u62a5\uff08\u6218\u6597\u5e94\u7b54\u5df2\u5173\u95ed\uff09len={}", var1 == null ? 0 : var1.length);
      return 0;
    } else if (var1 != null && var1.length >= 12) {
      int var3 = readU32(var1, 0);
      if (var3 != 960267203) {
        log.info("[combat] 0xA6B8 \u9b54\u6570=0x{} \u2260 0x{} \u21d2 \u53ea\u8bb0\u5f55", Integer.toHexString(var3), Integer.toHexString(960267203));
        return 0;
      } else {
        int var4 = readU32(var1, 4);
        int var5 = (var1.length - 8 - 3) / 109;
        int var6 = Math.min(var4, Math.max(0, var5));
        log.info("[combat] \u26050xA6B8 RequestProjectileHit count={} \u53ef\u89e3\u6790={} len={}", new Object[]{var4, var6, var1.length});
        int var7 = 0;

        for (int var8 = 0; var8 < var6; var8++) {
          int var9 = 8 + var8 * 109;
          int var10 = readU32(var1, var9 + 8);
          int var11 = readU32(var1, var9 + 12);
          // Projectiles can request a contact, never choose the damage, critical or back-attack bonus.
          if (var0==null || var0.villageEntry() || damageEngine==null || var10==var11) continue;
          boolean fromPlayer=var11==var0.playerSerial(), toPlayer=var10==var0.playerSerial();
          if(fromPlayer==toPlayer)continue;
          int npcSerial=fromPlayer?var10:var11;
          var opponent=opponents.get(npcSerial);
          if(opponent==null || DESTROYED.containsKey(npcSerial) || var0.combatMonsterHp(npcSerial)==0 || var0.combatPlayerHp()==0)continue;
          var npc=opponent.stats();
          if(!fromPlayer && npc.actor().stats().getOrDefault("AttackPower",0d)<=0)continue;
          long now=System.nanoTime();var stats=modifiers.apply(var0.actorStatusValues(),now);
          if(!Double.isFinite(stats.getOrDefault("AttackPower",0d)) || stats.getOrDefault("AttackPower",0d)<=0)continue;
          var player=new DamageFormulaEngine.Actor(roleLevel,true,"PLAYER",stats);
          var rng=ThreadLocalRandom.current();
          var target=fromPlayer?npc.actor():player;
          if(!damageEngine.canContact(target.stats().getOrDefault("Unhitable",0d)>0?"UNHITABLE":"",
                target.stats().getOrDefault("Airborne",0d)>0?"AIR":"STAND","","ALL",""))continue;
          var skill=fromPlayer?casts.take(now):null;
          boolean back=fromPlayer&&geometry.behind(npcSerial,now);
          var attack=new DamageFormulaEngine.Attack(skill==null?1:skill.rate(),back,false,skill==null?"":skill.element(),
              skill==null?"":skill.physical(),toughness.armored(npcSerial,now,npc.actor().stats().getOrDefault("SuperArmor",0d)>0),
              npc.actor().stats().getOrDefault("CounterWindow",0d)>0,false);
          double var13=damageEngine.roll(fromPlayer?player:npc.actor(),fromPlayer?npc.actor():player,
              attack,rng.nextDouble(),rng.nextDouble()).amount();
          double adjustment=fromPlayer?toughness.multiplier(npcSerial,now):1;
          if(fromPlayer)var13*=adjustment;
          if (fromPlayer && soloRaid != null && "BOSS".equals(npc.actor().rank())) {
            double ratio = var0.combatMonsterHp(npcSerial) / (double)npc.maxHp();
            double bonus=soloRaid.phaseSupport(Math.clamp(ratio,0,1),Math.max(0,System.nanoTime()-raidStarted)/1_000_000_000L);
            var13 *= bonus;adjustment *= bonus;
          }
          if(CHECK_DAMAGE && combatDb!=null && var0.characterId()>0) {
            var ceiling=org.jfzr.fairplay.CombatConsistencyValidator.ceiling(damageEngine,
                    fromPlayer?player:npc.actor(),target,attack,adjustment);
            var event=org.jfzr.fairplay.CombatConsistencyValidator.damage(var13,ceiling);
            if(!event.allowedEvent()){
              long owner=var0.characterId();
              var policy=new org.jfzr.fairplay.FairPlayEnforcementEngine.Policy(
                      org.jfzr.admin.ServerTuning.factor(combatDb,"observe"),
                      org.jfzr.admin.ServerTuning.factor(combatDb,"correct"),
                      org.jfzr.admin.ServerTuning.factor(combatDb,"quarantine"),
                      org.jfzr.admin.ServerTuning.factor(combatDb,"suspend"),30000);
              var scorer=integrity.computeIfAbsent(owner,unused->new org.jfzr.fairplay.FairPlayEnforcementEngine(policy));
              scorer.configure(policy);
              var decision=scorer.assess(owner,Math.max(0,System.nanoTime()/1_000_000L),event);
              boolean enforce=Boolean.getBoolean("jfzr.p9.fairplayEnforce")
                      && org.jfzr.admin.ServerTuning.factor(combatDb,"enforce")>=0.5;
              try {
                long banId=org.jfzr.fairplay.FairPlayBanStore.enforceDecision(combatDb,null,decision,var0.account(),"",enforce);
                if(banId>0 && var0.channel()!=null)var0.channel().close();
              } catch (Exception ignored) {
                org.jfzr.fairplay.SessionObservations.add(combatDb,decision);
              }
              continue;
            }
          }
          double hpBefore=var0.combatPlayerHp();
          double var15 = damageTarget(var0, var10, var11, var13);
          if (!(var15 < 0.0)) {
            if(fromPlayer)toughness.accepted(npcSerial,skill,var13,back,now);
            if(fromPlayer && var15==0)toughness.remove(npcSerial);
            byte[] var17 = buildChangeHpResult(var10, var15, true, SHOW_UI, var11);
            var2.accept(59254, var17);
            if (var10==var0.playerSerial() && hpBefore!=0 && var15==0.0) var2.accept(ReviveCodec.PLAYER_DEAD,ReviveCodec.dead(var10));
            var7++;
          }
        }

        return var7;
      }
    } else {
      log.info("[combat] 0xA6B8 len={} \u8fc7\u77ed\uff0c\u5ffd\u7565", var1 == null ? 0 : var1.length);
      return 0;
    }
  }

  public synchronized int onPlayerStatusDelta(Session var0, String var1, BiConsumer<Integer, byte[]> var2) {
    log.info("[combat] {} \u4e0a\u62a5\uff08\u72b6\u6001\u53d8\u5316\uff0c\u975e\u53d7\u51fb\uff09\u21d2 \u4e0d\u6263\u8840\u3001\u4e0d\u4e0b\u53d1", var1);
    return 0;
  }

  public synchronized double monsterMaxHp(int var0) {
    Double var1 = MONSTER_MAX_HP_MAP.get(var0);
    return var1 != null && var1 > 0.0 ? var1 : MONSTER_MAX_HP;
  }

  private double damageTarget(Session var0, int var1, int var2, double var3) {
    if (var1 == 0) {
      return -1.0;
    } else if (!var0.isTrialMentor(var1) && (!var0.isTrialMentor(var2) || var0.questNpcId(var1) != null)) {
      if (var1 == var0.playerSerial()) {
        double var10 = var0.combatPlayerHp();
        double var13 = var0.actorStatusValues().getOrDefault("MaxHp", 0.0);
        if (Double.isFinite(var13) && !(var13 <= 0.0)) {
          if (var10 < 0.0) {
            var10 = var13;
          }

          var10 = Math.min(var10, var13);
          double previousHp=var10;
          var10 = Math.max(0.0, var10 - var3);
          if (previousHp > var10) var0.stageRoom().metrics().hitTaken(var10==0.0);
          var0.combatPlayerHp(var10);
          log.info(
            "[combat] \u2605\u2605\u2605\u4e0b\u53d1 0xE776 ChangeHpResult target={} Hp={} \u2190 \u73a9\u5bb6\u88ab {} \u547d\u4e2d",
            new Object[]{var1, var10, var2}
          );
          return var10;
        } else {
          log.warn("[combat] Player HP pending authoritative MaxHp serial={}", var1);
          return -1.0;
        }
      } else {
        double var5 = var0.combatMonsterHp(var1);
        if (var5 < 0.0) {
          var5 = monsterMaxHp(var1);
        }

        if (var5 <= 0.0) {
          log.info("[combat] target={} \u8840\u91cf\u5df2\u4e3a 0\uff0c\u5ffd\u7565\u672c\u6b21\u547d\u4e2d\uff08\u4e0d\u91cd\u590d\u4e0b\u53d1\uff09", var1);
          return -1.0;
        } else {
          double var7 = Math.max(0.0, var5 - var3);
          var0.combatMonsterHp(var1, var7);
          String var9 = MONSTER_SERIALS.containsKey(var1) ? "\u602a\u7269" : "\u672a\u91c7\u96c6 Serial\uff08\u6309\u602a\u7269\u515c\u5e95\uff09";
          log.info(
            "[combat] \u2605\u2605\u2605\u4e0b\u53d1 0xE776 ChangeHpResult target={} Hp={} ({}) \u4e0a\u9650={} \u4f24\u5bb3={} \u2190 {} \u88ab {} \u547d\u4e2d",
            new Object[]{var1, var7, var5 + "\u2192" + var7, monsterMaxHp(var1), (long)var3, var9, var2}
          );
          if (var7 <= 0.0 && onMonsterDeath(var0, var1) && !isBossSector(var0)) {
            var0.monsterDeathOpenedDoor(true);
          }

          return var7;
        }
      }
    } else {
      return -1.0;
    }
  }

  public static byte[] buildChangeHpResult(int var0, double var1, boolean var3, boolean var4, int var5) {
    PacketWriter var6 = new PacketWriter();
    var6.u32((long)var0 & 4294967295L);
    if (HP_AS_INT) {
      // Integer clients must not see a death before the authoritative HP/death transition.
      var6.u64(var1 > 0.0 ? Math.max(1L, (long)var1) : 0L);
    } else {
      var6.f64(var1);
    }

    var6.u8(var3 ? 1 : 0);
    var6.u8(var4 ? 1 : 0);
    var6.u32((long)var5 & 4294967295L);
    if (var5 != 0) {
      var6.u32(CHANGE_HP_INFO_HASH < 0L ? 0L : CHANGE_HP_INFO_HASH);
    }

    return var6.toByteArray();
  }

  private static long readU64(byte[] var0, int var1) {
    if (var0 != null && var1 + 8 <= var0.length) {
      long var2 = 0L;

      for (int var4 = 7; var4 >= 0; var4--) {
        var2 = var2 << 8 | (long)var0[var1 + var4] & 255L;
      }

      return var2;
    } else {
      return 0L;
    }
  }

  public static int readU32Static(byte[] var0, int var1) {
    return readU32(var0, var1);
  }

  public static int readI32(byte[] var0, int var1) {
    return var0 != null && var1 + 4 <= var0.length
      ? var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | var0[var1 + 3] << 24
      : 0;
  }

  private static int readU32(byte[] var0, int var1) {
    return var0 != null && var1 + 4 <= var0.length
      ? var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24
      : 0;
  }

  private int readU32FromBody(Session var0) {
    return playerSerial;
  }

  public static byte[] buildDestroyActorsFrame(int... var0) {
    int var1 = var0 == null ? 0 : var0.length;
    PacketWriter var2 = new PacketWriter();
    var2.u16(9281);
    var2.u16(14652);
    var2.u32((long)var1);

    for (int var3 = 0; var3 < var1; var3++) {
      var2.u32((long)var0[var3] & 4294967295L);
    }

    var2.u16(25058);
    var2.u16(14652);
    var2.u32(0L);
    var2.u8(0).u8(0).u8(0);
    return var2.toByteArray();
  }

  public synchronized int[] aliveSerials() {
    if (SECTOR_ALIVE.isEmpty()) {
      return new int[0];
    } else {
      int[] var0 = new int[SECTOR_ALIVE.size()];
      int var1 = 0;

      for (Integer var3 : SECTOR_ALIVE.keySet()) {
        var0[var1++] = var3;
      }

      return var0;
    }
  }

  public synchronized void markDestroyed(int[] var0) {
    if (var0 != null) {
      for (int var4 : var0) {
        SECTOR_ALIVE.remove(var4);
        DESTROYED.put(var4, Boolean.TRUE);
      }
    }
  }

  public static byte[] buildDestroyActorsReply(byte[] var0) {
    if (var0 != null && var0.length >= 12) {
      int var1 = readU32(var0, 4);
      int var2 = (var0.length - 8 - 8 - 3) / 4;
      int var3 = Math.min(var1, Math.max(0, var2));
      PacketWriter var4 = new PacketWriter();
      var4.u16(9281);
      var4.u16(14652);
      var4.u32((long)var3);
      StringBuilder var5 = new StringBuilder();

      for (int var6 = 0; var6 < var3; var6++) {
        int var7 = readU32(var0, 8 + var6 * 4);
        var4.u32((long)var7 & 4294967295L);
        if (var6 > 0) {
          var5.append(',');
        }

        var5.append(var7);
      }

      var4.u16(25058);
      var4.u16(14652);
      var4.u32(0L);
      log.info(
        "[combat] \u26050x8C56 DestroyActors count={} serials=[{}] \u21d2 \u56de 0xF7C0 \u786e\u8ba4\uff08\u5e26\u5b57\u6bb5\u6807\u7b7e\uff09", var3, var5
      );
      return var4.toByteArray();
    } else {
      return null;
    }
  }

  public static byte[] buildDestroyActorsReply(byte[] var0, int[] var1) {
    byte[] var2 = buildDestroyActorsReply(var0);
    if (var2 != null && var1 != null && var1.length != 0) {
      int var3 = readU32(var2, 4);
      LinkedHashSet var4 = new LinkedHashSet();

      for (int var5 = 0; var5 < var3; var5++) {
        var4.add(Integer.valueOf(readU32(var2, 8 + var5 * 4)));
      }

      for (int var8 : var1) {
        var4.add(Integer.valueOf(var8));
      }

      if (var4.size() == var3) {
        return var2;
      } else {
        PacketWriter var10 = new PacketWriter();
        var10.u16(9281);
        var10.u16(14652);
        var10.u32((long)var4.size());
        StringBuilder var11 = new StringBuilder();

        for (Integer var13 : (java.lang.Iterable<Integer>)(java.lang.Iterable<?>)(var4)) {
          var10.u32((long)var13.intValue() & 4294967295L);
          if (var11.length() > 0) {
            var11.append(',');
          }

          var11.append(var13);
        }

        var10.u16(25058);
        var10.u16(14652);
        var10.u32(0L);
        log.info(
          "[combat] \u26050xF7C0 \u5e94\u7b54\u5e76\u5165\u5269\u4f59\u5c0f\u602a \u21d2 \u5408\u8ba1\u9500\u6bc1 {} \u53ea\uff1a[{}]", var4.size(), var11
        );
        return var10.toByteArray();
      }
    } else {
      return var2;
    }
  }

  private String sectorOf(Session var0) {
    if (var0 == null) {
      return FALLBACK_SECTOR.get();
    } else {
      String var1 = var0.combatSector();
      return var1 != null && !var1.isBlank() ? var1 : "Sector01";
    }
  }

  /** Only an already-destroyed, same-room boss named by a native wave condition can start a new phase. */
  private final java.util.Set<Integer> phaseStarted = new java.util.HashSet<>();
  public synchronized void onNativeBossReplacement(int serial, String triggerNpcId) {
    if (triggerNpcId == null || triggerNpcId.isBlank() || serial <= 0 || phaseStarted.contains(serial)) return;
    var next = opponents.get(serial);
    if (next == null || !"BOSS".equals(next.stats().actor().rank()) || DESTROYED.containsKey(serial)) return;
    // MONSTER_SERIALS contains "frame#..." display markers, not authoritative SDB identities.
    for (var entry : opponents.entrySet()) {
      int prior = entry.getKey();
      var prev = entry.getValue();
      if (prior != serial && triggerNpcId.equals(prev.npcId()) && Boolean.TRUE.equals(DESTROYED.get(prior))
          && "BOSS".equals(prev.stats().actor().rank())) {
        phaseStarted.add(serial);
        toughness.phase(serial, System.nanoTime());
        return;
      }
    }
  }

  public synchronized void setBossSerial(int var0) {
    bossSerial = var0;
  }

  public synchronized int bossSerial() {
    return bossSerial;
  }

  public synchronized boolean settlementDone() {
    return settleSent;
  }

  private long settlementVersion;
  public synchronized long reserveSettlement() {
    if (!settlementRequested) return -1;
    settlementRequested = false;
    return ++settlementVersion;
  }

  public synchronized void retrySettlement(long claim) {
    if (claim == settlementVersion && settleSent) settlementRequested = true;
  }

  public synchronized boolean takeSettlementRequested() {
    return reserveSettlement() >= 0;
  }

  public synchronized void setCurrentSector(Session var0, String var1) {
    String var2 = var0 == null ? FALLBACK_SECTOR.get() : var0.combatSector();
    if (var1 != null && !var1.isBlank() && !var1.equals(var2)) {
      resetSectorClear();
      log.info("[combat] \u5f53\u524d\u6247\u533a {} \u2192 {}\uff08\u95e8\u69db {}\uff09", new Object[]{var2, var1, ServerConfig.sectorClearRemain(var1)});
    }

    if (var0 == null) {
      FALLBACK_SECTOR.set(var1);
    } else {
      var0.combatSector(var1);
    }

    if (var1 != null && !var1.isBlank()) {
      List var3 = var0 == null ? NpcClassifier.basePopInfos(var1) : var0.baseNpcIds();
      int var4 = 0;

      for (String var6 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var3)) {
        NpcClassifier.Kind var7 = NpcClassifier.kindOf(var6);
        if (var7 == NpcClassifier.Kind.HOSTILE) {
          var4++;
        }
      }

      log.info(
        "[combat] \u5df2\u9884\u52a0\u8f7d\u57fa\u7840 PopInfos\uff1a{} \u5171 {} \u6761\uff08\u654c\u5bf9\u602a {} \u53ea\uff09",
        new Object[]{var1, var3.size(), var4}
      );
      flushPendingAlive(var0);
    }
  }

  public synchronized void setCurrentSectorQuiet(Session var0, String var1) {
    if (var0 == null) {
      FALLBACK_SECTOR.set(var1);
    } else {
      var0.combatSector(var1);
      if (var1 != null && !var1.isBlank()) {
        log.info("[combat] \u5df2\u5207\u6362\u6247\u533a {}\uff08\u9759\u9ed8\uff1a\u4e0d\u91cd\u7f6e\u6e05\u56fe\u72b6\u6001\uff09", var1);
      }
    }
  }

  public synchronized String currentSector() {
    return FALLBACK_SECTOR.get();
  }

  public synchronized boolean isBossSector() {
    return isBossSector(null);
  }

  public synchronized boolean isBossSector(Session var0) {
    if (var0 != null) {
      return var0.combatBossSector();
    } else {
      String var1 = sectorOf(var0);
      return var1 != null && var1.startsWith("Sector03");
    }
  }

  public synchronized boolean onMonsterDeath(Session var0, int var1) {
    toughness.remove(var1);physics.remove(var1);
    if (var0 != null) {
      var0.noteQuestDeath(var1);
    }

    SECTOR_ALIVE.remove(var1);
    DESTROYED.put(var1, Boolean.TRUE);
    noteBossDeath(var1);
    return sendSectorClearProbe(var0, "HP\u5f52\u96f6");
  }

  public static int[] sectorTailWithoutSpawn(int var0, int var1, int var2, int var3) {
    int var4 = -1;
    int var5 = -1;

    for (int var6 = var0; var6 <= var1; var6++) {
      int var7 = ServerFrameCatalog.opcodeAt(var6);
      if (var7 >= 0 && var7 != 63236) {
        if (var4 < 0) {
          var4 = var6;
        }

        var5 = var6;
      }
    }

    int var8 = var4 < 0 ? 1 : var4;
    int var9 = var4 < 0 ? 0 : var5;
    log.info(
      "[combat] \u5df2\u6e05\u6247\u533a\u91cd\u5165\uff1aspawn \u6bb5 #{}-#{} \u5254\u9664\u5237\u602a\u5e27\u540e\u4fdd\u7559 #{}-#{}\uff0ctail #{}-#{}",
      new Object[]{var0, var1, var8, var9, var2, var3}
    );
    return new int[]{var8, var9, var2, var3, 0, -1};
  }

  public synchronized boolean onActorDestroyed(Session var0, int var1) {
    // Live scene acknowledgements may remove visual objects, but cannot credit XP,
    // award loot, open a gate or settle a boss. Authoritative HP=0 does that once.
    if (var0 != null && formulas != null) return false;
    if (var0 != null) {
      var0.noteQuestDeath(var1);
    }

    SECTOR_ALIVE.remove(var1);
    DESTROYED.put(var1, Boolean.TRUE);
    noteBossDeath(var1);
    return sendSectorClearProbe(var0, "0x8C56");
  }

  private void noteBossDeath(int var0) {
    if (bossSerial != 0 && var0 == bossSerial) {
      bossDead = true;
      log.info(
        "[combat] \u2605\u2605\u2605\u9886\u4e3b\u533a\u771f boss serial={} \u5df2\u6b7b\u4ea1 \u21d2 \u6ee1\u8db3\u7ed3\u7b97\u524d\u7f6e\u6761\u4ef6", var0
      );
    }
  }

  public synchronized boolean sendSectorClearProbe(Session var0, String var1) {
    int var2 = SECTOR_ALIVE.size();
    int var3 = MONSTER_SERIALS.size();
    String var4 = sectorOf(var0);
    int var5 = tower!=null?0:ServerConfig.sectorClearRemain(var4);
    int var6 = SECTOR_CLASSIFIED.get();
    log.info(
      "[combat] \u6e05\u56fe\u8fdb\u5ea6[{}]\uff1a\u5b58\u6d3b={} \u2264 \u95e8\u69db={}\uff08\u5df2\u77e5NPC={}\uff09{}",
      new Object[]{var1, var2, var5, var3, var2 <= var5 ? " \u21d2 \u5224\u5b9a\u5df2\u6e05\u5b8c" : ""}
    );
    if(tower!=null){
      if(var2!=0||!PENDING_ALIVE.isEmpty()||var6<=0||tower.hasWave()||sectorCleared||settleSent)return false;
      sectorCleared=true;
      if(tower.last()){settleSent=true;settlementRequested=true;}
      if(var0!=null)var0.clearedSectors().add(org.jfzr.combat.ChaosTower.ID+"/Floor"+tower.number());
      return true;
    }
    if (isBossSector(var0)) {
      if (!bossDead) {
        log.info(
          "[combat] \u2605\u2605\u2605\u3010\u9886\u4e3b\u533a\u3011\u7b49\u5f85\u7ec8\u7ed3 BOSS \u6b7b\u4ea1\u540e\u7ed3\u7b97\uff08\u5c0f\u602a\u5269\u4f59={} \u4e0d\u53c2\u4e0e\u9886\u4e3b\u533a\u5224\u5b9a\uff09",
          var2
        );
        return false;
      } else if (settleSent) {
        log.info(
          "[combat] \u2605\u2605\u2605\u9886\u4e3b\u533a\u7ec8\u7ed3 BOSS \u5df2\u6b7b\u4ea1 \u21d2 \u7ed3\u7b97\u5df2\u4e0b\u53d1\u8fc7\uff08\u9632\u91cd\uff09"
        );
        return false;
      } else {
        settleSent = true;
        settlementRequested = true;
        log.info(
          "[combat] \u2605\u2605\u2605\u9886\u4e3b\u533a\u7ec8\u7ed3 BOSS serial={} \u5df2\u6b7b\u4ea1\uff08\u5c0f\u602a\u5269\u4f59={}\uff0c\u4e0d\u53c2\u4e0e\u5224\u5b9a\uff09 \u21d2 \u3010\u7ed3\u7b97\u6d41\u7a0b\u3011\u4e0b\u53d1\u5b98\u65b9\u7ed3\u7b97\u5e8f\u5217",
          bossSerial,
          var2
        );
        return true;
      }
    } else if (sectorCleared) {
      return false;
    } else if (var3 <= 0) {
      return false;
    } else if (var6 <= 0) {
      log.info(
        "[combat] \u6e05\u56fe\u8fdb\u5ea6[{}]\uff1a\u5df2\u77e5NPC={} \u4f46\u5c1a\u672a\u5206\u7c7b\u4efb\u4f55\u602a\uff08\u5206\u7c7b\u8868\u672a\u5c31\u7eea\uff09\u21d2 \u6682\u4e0d\u5224\u6e05",
        var1,
        var3
      );
      return false;
    } else if (var2 > var5) {
      return false;
    } else {
      if (var0 != null && var0.combatSector() != null) {
        String var7 = (var0.currentStage() == null ? "" : var0.currentStage()) + "/" + var0.combatSector();
        var0.clearedSectors().add(var7);
        log.info(
          "[combat] \u2605\u8bb0\u5f55\u5df2\u6e05\u6247\u533a\uff1a{}\uff08\u672c\u5c40\u5df2\u6e05 {} \u4e2a\uff09",
          var0.combatSector(),
          var0.clearedSectors().size()
        );
      }

      sectorCleared = true;
      log.info(
        "[combat] \u2605\u2605\u2605\u533a\u57df\u6e05\u7a7a{}\uff1a\u5b58\u6d3b={} \u2264 \u95e8\u69db={} \u21d2 \u4e0b\u53d1 0x3D5E SectorClear + 0x43D1 EnableWarpGate\uff08\u5f00\u95e8\uff09",
        new Object[]{var4 == null ? "" : " " + var4, var2, var5}
      );
      return true;
    }
  }

  public synchronized void resetSectorClear() {
    bossSerial = 0;
    DESTROYED.clear();
    SECTOR_ALIVE.clear();
    SECTOR_KIND_COUNT.clear();
    SECTOR_CLASSIFIED.set(0);
    PENDING_ALIVE.clear();
    SERIAL_REGIDX.clear();
    bossDead = false;
    settleSent = false;
    settlementRequested = false;
    settlementVersion++;
    MONSTER_SERIALS.clear();
    MONSTER_MAX_HP_MAP.clear();
    opponents.clear(); phaseStarted.clear(); baseSerials.clear();casts.clearWindow();geometry.reset();physics.clear();
    WAVE_LAST_BODIES.clear(); WAVE_LAST_F8EC=null; WAVE_SPAWNED.clear();
    sectorCleared = false;
    log.info(
      "[combat] \u5df2\u91cd\u7f6e\u6e05\u56fe/\u602a\u7269 Serial \u72b6\u6001\uff08\u8fdb\u5165\u65b0\u533a\u57df\uff0c\u5b58\u6d3b\u767b\u8bb0\u5df2\u6e05\u7a7a\uff09"
    );
  }

  public static byte[] buildSectorClear(int var0, String var1, boolean var2) {
    PacketWriter var3 = new PacketWriter();
    var3.u32((long)var0 & 4294967295L);
    String var4 = var1 == null ? "" : var1;
    if (var4.indexOf(0) < 0 && var4.length() <= 65534) {
      var3.bytes(RoleListBuilder.wstr(var4));
      var3.u8(var2 ? 1 : 0);
      return var3.toByteArray();
    } else {
      throw new IllegalArgumentException("Invalid sector movie path");
    }
  }

  public static byte[] buildEnableWarpGate(int var0) {
    PacketWriter var1 = new PacketWriter();
    var1.u32((long)var0 & 4294967295L);
    return var1.toByteArray();
  }

  public static byte[] buildChangeSectorLoadEnd(int var0, float var1, float var2, float var3) {
    return buildChangeSectorLoadEnd(var0, var1, var2, var3, 0.0F, 0.0F, 0.0F);
  }

  public static byte[] buildChangeSectorLoadEnd(int var0, float var1, float var2, float var3, float var4, float var5, float var6) {
    PacketWriter var7 = new PacketWriter();
    var7.u32((long)var0 & 4294967295L);
    var7.f32(var1);
    var7.f32(var2);
    var7.f32(var3);
    var7.f32(var4);
    var7.f32(var5);
    var7.f32(var6);
    return var7.toByteArray();
  }

  public synchronized List<int[]> planAdditionalNpcPop(byte[] var0, List<SdbSectorReader.WaveGroup> var1) {
    ArrayList var2 = new ArrayList();
    if (var0 != null && var0.length >= 12) {
      int var3 = readU32(var0, 0);
      int var4 = readU32(var0, 4);
      if (var1 != null && !var1.isEmpty()) {
        SdbSectorReader.WaveGroup var14 = null;

        for (SdbSectorReader.WaveGroup var18 : var1) {
          if (var18.triggerIndex() == var3) {
            if (var18.infoIndex() == var4) {
              var14 = var18;
              break;
            }

            if (var14 == null) {
              var14 = var18;
            }
          }
        }

        if (var14 == null) {
          log.info("[combat] \u26050x59CB \u7ec4={} \u5728 DB \u6ce2\u6b21\u8868\u4e2d\u4e0d\u5b58\u5728\uff0c\u4ec5\u56de\u6267", var3);
          return var2;
        } else {
          List var16 = var14.entries();
          ArrayList var19 = new ArrayList();
          if (var16.size() > 1 && hasWeights(var16)) {
            double var20 = ThreadLocalRandom.current().nextDouble();
            double var22 = 0.0;
            int var23 = var16.size() - 1;

            for (int var13 = 0; var13 < var16.size(); var13++) {
              var22 += ((SdbSectorReader.WaveEntry)var16.get(var13)).rate();
              if (var20 < var22) {
                var23 = var13;
                break;
              }
            }

            var19.add((SdbSectorReader.WaveEntry)var16.get(var23));
            log.info(
              "[combat] \u26050x59CB \u7ec4{} \u52a0\u6743\u62bd\u7b7e r={} \u2192 regIdx={} ({})",
              new Object[]{
                var3,
                String.format("%.3f", var20),
                ((SdbSectorReader.WaveEntry)var16.get(var23)).registryIndex(),
                ((SdbSectorReader.WaveEntry)var16.get(var23)).npcId()
              }
            );
          } else {
            var19.addAll(var16);
            log.info("[combat] \u26050x59CB \u7ec4{} \u5168\u5237 {} \u6761\uff08DB \u63a8\u5bfc\uff09", var3, var16.size());
          }

          spawnWave(var2, var19);
          replyF8ec(var3, var4);
          return var2;
        }
      } else {
        log.warn("[combat] 0x59CB \u7ec4={} \u65e0 DB \u6ce2\u6b21\u8868\uff0c\u56de\u9000\u5185\u7f6e\u8868", var3);
        if (var3 >= 0 && var3 < WAVE_INDICES.length) {
          int[] var5 = WAVE_INDICES[var3];
          ArrayList var6 = new ArrayList();
          if (var3 == 0) {
            double var7 = ThreadLocalRandom.current().nextDouble();
            double var9 = 0.0;
            int var11 = var5.length - 1;

            for (int var12 = 0; var12 < var5.length; var12++) {
              var9 += WAVE0_RATES[var12];
              if (var7 < var9) {
                var11 = var12;
                break;
              }
            }

            var6.add(new SdbSectorReader.WaveEntry(var5[var11], "?", WAVE0_RATES[var11], null));
          } else {
            for (int var10 : var5) {
              var6.add(new SdbSectorReader.WaveEntry(var10, "?", 1.0, null));
            }
          }

          spawnWave(var2, var6);
          replyF8ec(var3, var4);
          return var2;
        } else {
          return var2;
        }
      }
    } else {
      log.info("[combat] 0x59CB \u8fc7\u77ed len={}", var0 == null ? 0 : var0.length);
      return var2;
    }
  }

  private static boolean hasWeights(List<SdbSectorReader.WaveEntry> var0) {
    for (SdbSectorReader.WaveEntry var2 : var0) {
      if (var2.rate() < 1.0) {
        return true;
      }
    }

    return false;
  }

  private void spawnWave(List<int[]> var0, List<SdbSectorReader.WaveEntry> var1) {
    for (SdbSectorReader.WaveEntry var3 : var1) {
      int var4 = WAVE_SERIAL.incrementAndGet();
      WAVE_LAST_BODIES.put(var4, buildCreatePopInfoNpc(var3.registryIndex(), var4, WAVE_LAST_PLAYER, 270L, 270L));
      var0.add(new int[]{63236, var3.registryIndex()});
      log.info(
        "[combat]   \u2605\u6ce2\u6b21\u5efa\u602a regIdx={} serial={} npc={} rate={}", new Object[]{var3.registryIndex(), var4, var3.npcId(), var3.rate()}
      );
    }
  }

  private void replyF8ec(int var0, int var1) {
    PacketWriter var2 = new PacketWriter();
    var2.u32((long)var0 & 4294967295L);
    var2.u32((long)var1 & 4294967295L);
    WAVE_LAST_F8EC = var2.toByteArray();
  }

  public synchronized List<int[]> planAdditionalNpcPop(byte[] var0) {
    ArrayList var1 = new ArrayList();
    if (var0 != null && var0.length >= 12) {
      int var2 = readU32(var0, 0);
      int var3 = readU32(var0, 4);
      if (var2 >= 0 && var2 < WAVE_INDICES.length) {
        int[] var4 = WAVE_INDICES[var2];
        int[] var5;
        if (var2 == 0) {
          double var6 = ThreadLocalRandom.current().nextDouble();
          double var8 = 0.0;
          int var10 = var4.length - 1;

          for (int var11 = 0; var11 < var4.length; var11++) {
            var8 += WAVE0_RATES[var11];
            if (var6 < var8) {
              var10 = var11;
              break;
            }
          }

          var5 = new int[]{var4[var10]};
          log.info(
            "[combat] \u26050x59CB \u7ec40 \u52a0\u6743\u62bd\u7b7e r={} \u2192 \u6ce8\u518c\u8868\u4e0b\u6807 {}", String.format("%.3f", var6), var4[var10]
          );
        } else {
          var5 = var4;
          log.info("[combat] \u26050x59CB \u7ec4{} \u5168\u5237 {} \u6761", var2, var4.length);
        }

        for (int var9 : var5) {
          int var15 = WAVE_SERIAL.incrementAndGet();
          var1.add(new int[]{63236, 0});
          var1.set(var1.size() - 1, new int[]{63236, 0});
          WAVE_LAST_BODIES.put(var15, buildCreatePopInfoNpc(var9, var15, WAVE_LAST_PLAYER, 270L, 270L));
          log.info("[combat]   \u2605\u6ce2\u6b21\u5efa\u602a \u6ce8\u518c\u8868\u4e0b\u6807={} serial={} MaxHp=270", var9, var15);
        }

        PacketWriter var13 = new PacketWriter();
        var13.u32((long)var2 & 4294967295L);
        var13.u32((long)var3 & 4294967295L);
        WAVE_LAST_F8EC = var13.toByteArray();
        return var1;
      } else {
        log.info(
          "[combat] \u26050x59CB RequestAdditionalNpcPop \u7ec4={} InfoIndex={} \u8d85\u51fa\u5df2\u5efa\u6a21\u8303\u56f4\uff0c\u4ec5\u56de\u6267", var2, var3
        );
        return var1;
      }
    } else {
      log.info("[combat] 0x59CB \u8fc7\u77ed len={}", var0 == null ? 0 : var0.length);
      return var1;
    }
  }

  public synchronized int nextWaveSerial() {
    return WAVE_SERIAL_SEQ.incrementAndGet();
  }

  public synchronized void noteWaveSerial(int var0) {
    WAVE_SPAWNED.add(var0);
  }

  public synchronized int waveSpawnedCount() {
    return WAVE_SPAWNED.size();
  }

  public synchronized void resetWaveSerials() {
    WAVE_SPAWNED.clear();
  }

  public synchronized Map<Integer, byte[]> takeWaveBodies() {
    LinkedHashMap var0 = new LinkedHashMap<>(WAVE_LAST_BODIES);
    WAVE_LAST_BODIES.clear();
    return var0;
  }

  public synchronized byte[] takeF8ec() {
    byte[] var0 = WAVE_LAST_F8EC;
    WAVE_LAST_F8EC = null;
    return var0;
  }

  public synchronized void setWavePlayer(int var0) {
    WAVE_LAST_PLAYER = var0;
  }

  public synchronized int wavePlayerSerial() {
    return WAVE_LAST_PLAYER;
  }

  public static byte[] buildCreatePopInfoNpc(int var0, int var1, int var2, long var3, long var5) {
    return NpcSpawnCodec.encode(
      new NpcSpawnCodec.CreatePopInfoNpc(var0, var1, var2, ThreadLocalRandom.current().nextInt(), -1, var5, var3, null, NpcSpawnCodec.Buffs.empty(), Map.of())
    );
  }
}
