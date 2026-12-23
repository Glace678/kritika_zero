/* 【模块职责】区分显式波次怪与按 PopInfo 索引创建的初始怪，保留生命和状态。
 * 【上游入口与下游输出】StageBusinessFrames 构造 0xF704；UniversalStageRegression 回读 0xF704、0x6D54。
 * 【线程模型与不变量】不分配序号、不扣血；两个布局的序号和生命字段不可混用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 UniversalStageRegression、StageRegistryRegression。
 */

package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class NpcSpawnCodec {
  public static final int CREATE_NPC = 27988;

  private NpcSpawnCodec() {}

  public static NpcSpawnCodec.CreateNpc wave(
      String waveKey,
      String inputWaveKey,
      int waveIndex,
      int inputWaveIndex,
      float amount,
      float inputAmount,
      float localAmount,
      float amount2,
      float amount3,
      long waveId,
      float amount4,
      float amount5,
      float amount6) {
    return new NpcSpawnCodec.CreateNpc(
        waveKey,
        "NPC",
        inputWaveKey == null ? "" : inputWaveKey,
        "",
        waveIndex,
        0,
        0,
        inputWaveIndex,
        waveId,
        0,
        waveId,
        0,
        0,
        1,
        -1,
        new NpcSpawnCodec.Vec2(amount, inputAmount),
        new NpcSpawnCodec.Vec3(localAmount, amount2, amount3),
        new NpcSpawnCodec.Vec3(amount4, amount5, amount6),
        new NpcSpawnCodec.Flags(
            true, true, false, false, false, false, true, false, false, false, false),
        Map.of(),
        NpcSpawnCodec.Buffs.empty());
  }

  public static byte[] encode(NpcSpawnCodec.CreateNpc createNpc) {
    Objects.requireNonNull(createNpc);
    NpcSpawnWriter writer = new NpcSpawnWriter();
    writer.string(createNpc.npcId);
    writer.string(createNpc.teamId);
    writer.string(createNpc.defaultActionId);
    writer.string(createNpc.locationId);
    writer.u32(createNpc.serial);
    writer.u32(createNpc.masterSerial);
    writer.u32(createNpc.requestSerial);
    writer.u32(createNpc.ownerSerial);
    writer.i64(createNpc.hp);
    writer.u32(createNpc.mp);
    writer.i64(createNpc.maxHp);
    writer.u32(createNpc.maxMp);
    writer.u32(createNpc.randomSeed);
    writer.u32(createNpc.level);
    writer.u32(createNpc.miscIndex);
    writer.vec(createNpc.position);
    writer.vec(createNpc.direction);
    writer.vec(createNpc.scale);
    NpcSpawnCodec.Flags currentFlags = createNpc.flags;
    writer.bool(currentFlags.dropItemWhenDie);
    writer.bool(currentFlags.giveExpWhenDie);
    writer.bool(currentFlags.requestFromClient);
    writer.bool(currentFlags.requestFromPlayer);
    writer.bool(currentFlags.attachEffectWhenCreated);
    writer.bool(currentFlags.controllable);
    writer.bool(currentFlags.stageObject);
    writer.bool(currentFlags.stageFailObject);
    writer.bool(currentFlags.uninfluencedByQuest);
    writer.bool(currentFlags.intrusionNpcDropItem);
    writer.bool(currentFlags.createByClient);
    writer.emptyStatus();
    writer.bundle(createNpc.statusBundle);
    writer.buffs(createNpc.buffs);
    return writer.bytes();
  }

  public static byte[] encode(NpcSpawnCodec.CreatePopInfoNpc createPopInfoNpc) {
    Objects.requireNonNull(createPopInfoNpc);
    NpcSpawnWriter writer = new NpcSpawnWriter();
    writer.u32(createPopInfoNpc.index);
    writer.u32(createPopInfoNpc.serial);
    writer.u32(createPopInfoNpc.stageMasterSerial);
    writer.u32(createPopInfoNpc.randomSeed);
    writer.u32(createPopInfoNpc.miscIndex);
    writer.i64(createPopInfoNpc.maxHp);
    writer.i64(createPopInfoNpc.hp);
    if (createPopInfoNpc.scale != null) {
      writer.vec(createPopInfoNpc.scale);
    }

    writer.buffs(createPopInfoNpc.buffs);
    writer.bundle(createPopInfoNpc.statusBundle);
    return writer.bytes();
  }

  public static NpcSpawnCodec.Decoded<NpcSpawnCodec.CreateNpc> decodeCreateNpc(byte[] payload) {
    NpcSpawnReader reader = new NpcSpawnReader(payload);
    String currentString = reader.string("NpcId");
    String localString = reader.string("TeamId");
    String string2 = reader.string("DefaultActionId");
    String string3 = reader.string("LocationId");
    int currentU32 = reader.u32("Serial");
    int localU32 = reader.u32("MasterSerial");
    int u322 = reader.u32("RequestSerial");
    int u323 = reader.u32("OwnerSerial");
    long currentI64 = reader.i64("Hp");
    int currentI32 = reader.i32("Mp");
    long localI64 = reader.i64("MaxHp");
    int localI32 = reader.i32("MaxMp");
    int u324 = reader.u32("RandomSeed");
    int u325 = reader.u32("Level");
    int u326 = reader.u32("MiscIndex");
    NpcSpawnCodec.Vec2 currentVec2 = reader.vec2("Position");
    NpcSpawnCodec.Vec3 currentVec3 = reader.vec3("Direction");
    NpcSpawnCodec.Vec3 localVec3 = reader.vec3("Scale");
    NpcSpawnCodec.Flags currentFlags = readCreateNpcFlags(reader);
    reader.emptyStatus();
    Map lookup = reader.bundle();
    NpcSpawnCodec.Buffs currentBuffs = reader.buffs();
    reader.end();
    return new NpcSpawnCodec.Decoded<>(
        new NpcSpawnCodec.CreateNpc(
            currentString,
            localString,
            string2,
            string3,
            currentU32,
            localU32,
            u322,
            u323,
            currentI64,
            currentI32,
            localI64,
            localI32,
            u324,
            u325,
            u326,
            currentVec2,
            currentVec3,
            localVec3,
            currentFlags,
            lookup,
            currentBuffs),
        reader.fields());
  }

  private static NpcSpawnCodec.Flags readCreateNpcFlags(NpcSpawnReader reader) {
    return new NpcSpawnCodec.Flags(
        reader.bool("DropItemWhenDie"),
        reader.bool("GiveExpWhenDie"),
        reader.bool("RequestFromClient"),
        reader.bool("RequestFromPlayer"),
        reader.bool("AttachEffectWhenCreated"),
        reader.bool("IsControllable"),
        reader.bool("IsStageObject"),
        reader.bool("IsStageFailObject"),
        reader.bool("UninfluencedByQuest"),
        reader.bool("IsIntrusionNpcDropItem"),
        reader.bool("IsCreateByClient"));
  }

  public static NpcSpawnCodec.Decoded<NpcSpawnCodec.CreatePopInfoNpc> decodeCreatePopInfoNpc(
      byte[] payload) {
    NpcSpawnReader reader = new NpcSpawnReader(payload);
    int currentU32 = reader.u32("Index");
    int localU32 = reader.u32("Serial");
    int u322 = reader.u32("StageMasterSerial");
    int u323 = reader.u32("RandomSeed");
    int u324 = reader.u32("MiscIndex");
    long currentI64 = reader.i64("MaxHp");
    long localI64 = reader.i64("Hp");
    NpcSpawnCodec.Vec3 currentVec3 = u324 == -1 ? null : reader.vec3("Scale");
    NpcSpawnCodec.Buffs currentBuffs = reader.buffs();
    Map lookup = reader.bundle();
    reader.end();
    return new NpcSpawnCodec.Decoded<>(
        new NpcSpawnCodec.CreatePopInfoNpc(
            currentU32,
            localU32,
            u322,
            u323,
            u324,
            currentI64,
            localI64,
            currentVec3,
            currentBuffs,
            lookup),
        reader.fields());
  }

  static int hash(String inputIndex) {
    long identifier = 0L;

    for (int currentIndex = 0; currentIndex < inputIndex.length(); currentIndex++) {
      identifier = ((long) (inputIndex.charAt(currentIndex) % 31) + identifier * 31L) % 64000000L;
    }

    return (int) identifier & 65535;
  }

  public static record BuffInstance(
      String buffId,
      int level,
      int serial,
      int casterSerial,
      int casterOwnerSerial,
      int targetSerial,
      long endTimeMicrosSince1400,
      float duration,
      int randomSeed) {
    public BuffInstance(
        String buffId,
        int level,
        int serial,
        int casterSerial,
        int casterOwnerSerial,
        int targetSerial,
        long endTimeMicrosSince1400,
        float duration,
        int randomSeed) {
      NpcSpawnFieldRules.validString(buffId);
      NpcSpawnFieldRules.finite(duration);
      this.buffId = buffId;
      this.level = level;
      this.serial = serial;
      this.casterSerial = casterSerial;
      this.casterOwnerSerial = casterOwnerSerial;
      this.targetSerial = targetSerial;
      this.endTimeMicrosSince1400 = endTimeMicrosSince1400;
      this.duration = duration;
      this.randomSeed = randomSeed;
    }
  }

  public static record Buffs(List<NpcSpawnCodec.BuffInstance> list, int nextSerial) {
    public Buffs(List<NpcSpawnCodec.BuffInstance> list, int nextSerial) {
      list = List.copyOf(list);
      this.list = list;
      this.nextSerial = nextSerial;
    }

    public static NpcSpawnCodec.Buffs empty() {
      return new NpcSpawnCodec.Buffs(List.of(), 0);
    }
  }

  public static record CreateNpc(
      String npcId,
      String teamId,
      String defaultActionId,
      String locationId,
      int serial,
      int masterSerial,
      int requestSerial,
      int ownerSerial,
      long hp,
      int mp,
      long maxHp,
      int maxMp,
      int randomSeed,
      int level,
      int miscIndex,
      NpcSpawnCodec.Vec2 position,
      NpcSpawnCodec.Vec3 direction,
      NpcSpawnCodec.Vec3 scale,
      NpcSpawnCodec.Flags flags,
      Map<Integer, Double> statusBundle,
      NpcSpawnCodec.Buffs buffs) {
    public CreateNpc(
        String npcId,
        String teamId,
        String defaultActionId,
        String locationId,
        int serial,
        int masterSerial,
        int requestSerial,
        int ownerSerial,
        long hp,
        int mp,
        long maxHp,
        int maxMp,
        int randomSeed,
        int level,
        int miscIndex,
        NpcSpawnCodec.Vec2 position,
        NpcSpawnCodec.Vec3 direction,
        NpcSpawnCodec.Vec3 scale,
        NpcSpawnCodec.Flags flags,
        Map<Integer, Double> statusBundle,
        NpcSpawnCodec.Buffs buffs) {
      NpcSpawnFieldRules.validString(npcId);
      NpcSpawnFieldRules.validString(teamId);
      NpcSpawnFieldRules.validString(defaultActionId);
      NpcSpawnFieldRules.validString(locationId);
      Objects.requireNonNull(position);
      Objects.requireNonNull(direction);
      Objects.requireNonNull(scale);
      Objects.requireNonNull(flags);
      Objects.requireNonNull(buffs);
      statusBundle = NpcSpawnFieldRules.checkedValues(statusBundle);
      this.npcId = npcId;
      this.teamId = teamId;
      this.defaultActionId = defaultActionId;
      this.locationId = locationId;
      this.serial = serial;
      this.masterSerial = masterSerial;
      this.requestSerial = requestSerial;
      this.ownerSerial = ownerSerial;
      this.hp = hp;
      this.mp = mp;
      this.maxHp = maxHp;
      this.maxMp = maxMp;
      this.randomSeed = randomSeed;
      this.level = level;
      this.miscIndex = miscIndex;
      this.position = position;
      this.direction = direction;
      this.scale = scale;
      this.flags = flags;
      this.statusBundle = statusBundle;
      this.buffs = buffs;
    }
  }

  public static record CreatePopInfoNpc(
      int index,
      int serial,
      int stageMasterSerial,
      int randomSeed,
      int miscIndex,
      long maxHp,
      long hp,
      NpcSpawnCodec.Vec3 scale,
      NpcSpawnCodec.Buffs buffs,
      Map<Integer, Double> statusBundle) {
    public CreatePopInfoNpc(
        int index,
        int serial,
        int stageMasterSerial,
        int randomSeed,
        int miscIndex,
        long maxHp,
        long hp,
        NpcSpawnCodec.Vec3 scale,
        NpcSpawnCodec.Buffs buffs,
        Map<Integer, Double> statusBundle) {
      if (miscIndex == -1 != (scale == null)) {
        throw new IllegalArgumentException("Scale condition does not match MiscIndex");
      } else {
        Objects.requireNonNull(buffs);
        statusBundle = NpcSpawnFieldRules.checkedValues(statusBundle);
        this.index = index;
        this.serial = serial;
        this.stageMasterSerial = stageMasterSerial;
        this.randomSeed = randomSeed;
        this.miscIndex = miscIndex;
        this.maxHp = maxHp;
        this.hp = hp;
        this.scale = scale;
        this.buffs = buffs;
        this.statusBundle = statusBundle;
      }
    }
  }

  public static record Decoded<T>(T value, List<NpcSpawnCodec.Field> fields) {
    public Decoded(T value, List<NpcSpawnCodec.Field> fields) {
      fields = List.copyOf(fields);
      this.value = (T) value;
      this.fields = fields;
    }
  }

  public static record Field(String name, String type, int offset, int bytes, Object value) {}

  public static record Flags(
      boolean dropItemWhenDie,
      boolean giveExpWhenDie,
      boolean requestFromClient,
      boolean requestFromPlayer,
      boolean attachEffectWhenCreated,
      boolean controllable,
      boolean stageObject,
      boolean stageFailObject,
      boolean uninfluencedByQuest,
      boolean intrusionNpcDropItem,
      boolean createByClient) {}

  public static record Vec2(float x, float z) {
    public Vec2(float x, float z) {
      NpcSpawnFieldRules.finite(x);
      NpcSpawnFieldRules.finite(z);
      this.x = x;
      this.z = z;
    }
  }

  public static record Vec3(float x, float y, float z) {
    public Vec3(float x, float y, float z) {
      NpcSpawnFieldRules.finite(x);
      NpcSpawnFieldRules.finite(y);
      NpcSpawnFieldRules.finite(z);
      this.x = x;
      this.y = y;
      this.z = z;
    }
  }

}
