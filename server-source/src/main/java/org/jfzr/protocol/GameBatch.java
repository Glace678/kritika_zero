package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class GameBatch {
  private static final ThreadLocal<GameBatch.Request> CURRENT = new ThreadLocal<>();

  private GameBatch() {
  }

  public static GameBatch.Scope forSession(GameContext var0, Session var1) {
    GameBatch.Request var2 = CURRENT.get();
    CURRENT.set(new GameBatch.Request(Objects.requireNonNull(var0), Objects.requireNonNull(var1), new ServerFrameCatalog(var0),new java.util.HashMap<>()));
    return new GameBatch.Scope(var2);
  }

  /** Registered only by the authoritative role snapshot. Lives solely in the current request. */
  public static void registerWardrobe(GameContext ctx,long cid){
    var r=CURRENT.get();if(r==null||r.context()!=ctx||org.jfzr.feature.SoloGuildProgress.catalog(ctx.database())==null)return;
    var items=org.jfzr.feature.Phase3Gear.worn(ctx.database(),cid);
    if(items.isEmpty()){r.wardrobe().values().removeIf(w->w.character()==cid);return;}
    var ch=ctx.characters().findById(cid);
    if(ch!=null)r.wardrobe().put(ch.name(),new RoleListBuilder.Wardrobe(cid,items));
  }
  static byte[] appearance(int op,byte[] body){
    if(op!=48117&&op!=16326&&op!=56648&&op!=7641&&op!=24299)return body;
    var r=CURRENT.get();if(r==null||r.wardrobe().isEmpty())return body;
    return RoleListBuilder.withWardrobe(r.context(),r.wardrobe(),op,body);
  }
  static GameContext context() {
    return request().context;
  }

  static Session session() {
    return request().session;
  }

  private static GameBatch.Request request() {
    GameBatch.Request var0 = CURRENT.get();
    if (var0 == null) {
      throw new IllegalStateException("Frame operations require an active server/session scope");
    } else {
      return var0;
    }
  }

  public static List<GameBatch.Frame> load() {
    GameBatch.Request var0 = request();
    ServerFrameCatalog var1 = var0.catalog.readOnlyBurst(var0.session);
    ArrayList var2 = new ArrayList();

    for (ServerFrameCatalog.Definition var4 : ServerFrameCatalog.metadata()) {
      int var5 = var4.opcode();
      if (var5 != 36249 && var5 != 40805 && var5 != 7641 && var5 != 39432) {
        GameBatch.Frame var6 = var1.frame(var0.session, var4.referenceId());
        if (var6 != null) {
          var2.add(var6);
        }
      }
    }

    return List.copyOf(var2);
  }

  public static List<GameBatch.Frame> all() {
    return new ArrayList<>(load());
  }

  public static GameBatch.Frame byIdx(int var0) {
    GameBatch.Request var1 = request();
    return ServerFrameCatalog.opcodeAt(var0) < 0 ? byOpcode(var0) : var1.catalog.frame(var1.session, var0);
  }

  public static GameBatch.Frame byOpcode(int var0) {
    GameBatch.Request var1 = request();
    Packet var2 = var1.catalog.packet(var1.session, var0);
    if (var2 == null) {
      return null;
    } else {
      int var3=Indices.BY_OPCODE.getOrDefault(var0,0);
      return new GameBatch.Frame(var3, var0, var2.body(), "server business protocol");
    }
  }

  private static final class Indices {
    static final java.util.Map<Integer,Integer> BY_OPCODE=build();
    static java.util.Map<Integer,Integer> build(){var m=new java.util.HashMap<Integer,Integer>();for(var d:ServerFrameCatalog.metadata())m.putIfAbsent(d.opcode(),d.referenceId());return java.util.Map.copyOf(m);}
  }

  public static record Frame(int idx, int opcode, byte[] body, String name) {
    public String opcodeHex() {
      return "0x" + Integer.toHexString(this.opcode).toUpperCase();
    }
  }

  private static record Request(GameContext context, Session session, ServerFrameCatalog catalog,java.util.Map<String,RoleListBuilder.Wardrobe> wardrobe) {
  }

  public static final class Scope implements AutoCloseable {
    private final GameBatch.Request previous;

    private Scope(GameBatch.Request var1) {
      this.previous = var1;
    }

    @Override
    public void close() {
      if (this.previous == null) {
        GameBatch.CURRENT.remove();
      } else {
        GameBatch.CURRENT.set(this.previous);
      }
    }
  }
}
