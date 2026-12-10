package org.jfzr.combat;

import java.util.*;
import java.util.concurrent.TimeUnit;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Uses only existing typed status messages, serialized on the owning channel event loop. */
public final class CombatFeedbackSync {
    private CombatFeedbackSync() { }
    public static List<Packet> frames(ToughnessEngine.Snapshot state) {
        return framesWithBonuses(state, Map.of());
    }
    public static List<Packet> framesWithBonuses(ToughnessEngine.Snapshot state, Map<String, Double> extraNumeric) {
        Map<Long,Double> values=new LinkedHashMap<>();
        values.put(key("MaxToughnessGauge"),state.maximum());
        values.put(key("CurrentToughnessGauge"),state.current());
        if(extraNumeric!=null){
            for(var e:extraNumeric.entrySet()){
                if(e.getKey()!=null && e.getValue()!=null && Double.isFinite(e.getValue()))
                    values.put(key(e.getKey()),e.getValue());
            }
        }
        Map<Long,String> flags=new LinkedHashMap<>();
        flags.put(key("UseThoughnessGauge"),"true");
        flags.put(key("IsOnToughnessGauge"),Boolean.toString(state.armored()));
        flags.put(key("SuperArmor"),Boolean.toString(state.armored()));
        flags.put(key("AiAttackedBySuperArmorCrash"),Boolean.toString(state.broken()));
        return List.of(new Packet(8730,NativeStructuredCodec.encode(8730,
            Map.of("ActorSerial",Integer.toUnsignedLong(state.serial()),"StatusBundle",entries(values)))),
            new Packet(27309,NativeStructuredCodec.encode(27309,Map.of("ActorSerial",Integer.toUnsignedLong(state.serial()),
                "StatusBundle",entries(flags),"IsRevive",0L))));
    }
    private static List<Map<String,Object>> entries(Map<Long,?> values) {
        List<Map<String,Object>> entries=new ArrayList<>();
        for(var value:values.entrySet()) entries.add(Map.of("Key",value.getKey(),"Value",value.getValue()));
        return entries;
    }
    private static long key(String name) { return Integer.toUnsignedLong(ItemHash.of(name)); }
    private static void emitDirty(GameContext context, Session session, StageCombatState combat, ToughnessEngine engine) {
        long now = System.nanoTime();
        Set<Integer> multiManaged = new HashSet<>();
        for (var hook : combat.toughnessHooks()) {
            if (hook instanceof org.jfzr.combat.p5.MultiStageToughnessController ctrl) {
                for (var snap : ctrl.drainDirty(now)) {
                    multiManaged.add(snap.actorSerial());
                    for (Packet packet : ctrl.encodeWireFrames(snap)) context.sendPacket(session, packet);
                }
            }
        }
        for (var value : engine.drain(now)) {
            if (!multiManaged.contains(value.serial())) {
                for (Packet packet : frames(value)) context.sendPacket(session, packet);
            }
        }
    }
    public static void flush(GameContext context,Session session) {
        var combat=session.stageRoom().combat();
        var engine=combat.toughness();
        if(!engine.enabled() || session.villageEntry())return;
        emitDirty(context, session, combat, engine);
    }
    public static void start(GameContext context,Session session) {
        var combat=session.stageRoom().combat();
        var engine=combat.toughness();
        if(!engine.enabled() || session.villageEntry()) return;
        long epoch=engine.beginSchedule();if(epoch<0)return;
        var loop=session.channel().eventLoop();
        try {
            schedule(loop, () -> engine.sameGeneration(epoch) && session.channel().isActive()
                    && !session.shutdownRequested() && !session.villageEntry()
                    && session.stageRoom().combat().toughness() == engine, () -> {
                emitDirty(context, session, combat, engine);
            }, () -> engine.scheduleStopped(epoch));
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            engine.scheduleStopped(epoch);
        }
    }

    static void schedule(io.netty.util.concurrent.EventExecutor loop, java.util.function.BooleanSupplier active,
                         Runnable publish, Runnable stopped) {
        var holder = new java.util.concurrent.atomic.AtomicReference<io.netty.util.concurrent.ScheduledFuture<?>>();
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var task = loop.scheduleAtFixedRate(() -> {
            if (active.getAsBoolean()) { publish.run(); return; }
            cancelled.set(true);
            var future = holder.get();
            if (future != null) future.cancel(false);
        }, 0, 100, TimeUnit.MILLISECONDS);
        holder.set(task);
        task.addListener(result -> {
            stopped.run();
            if (!result.isCancelled() && !result.isSuccess())
                org.slf4j.LoggerFactory.getLogger(CombatFeedbackSync.class).warn("Combat feedback paused", result.cause());
        });
        if (cancelled.get()) task.cancel(false);
    }
}
