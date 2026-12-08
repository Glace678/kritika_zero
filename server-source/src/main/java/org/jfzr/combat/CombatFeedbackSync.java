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
        Map<Long,Double> values=new LinkedHashMap<>();
        values.put(key("MaxToughnessGauge"),state.maximum());
        values.put(key("CurrentToughnessGauge"),state.current());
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
    public static void flush(GameContext context,Session session) {
        var engine=session.stageRoom().combat().toughness();
        if(!engine.enabled() || session.villageEntry())return;
        for(var value:engine.drain(System.nanoTime())) for(Packet packet:frames(value))context.sendPacket(session,packet);
    }
    public static void start(GameContext context,Session session) {
        var engine=session.stageRoom().combat().toughness();
        if(!engine.enabled() || session.villageEntry()) return;
        long epoch=engine.beginSchedule();if(epoch<0)return;
        var loop=session.channel().eventLoop();
        final java.util.concurrent.ScheduledFuture<?>[] handle=new java.util.concurrent.ScheduledFuture<?>[1];
        Runnable tick=()->{
            boolean same=engine.sameGeneration(epoch);
            if(!same || !session.channel().isActive() || session.shutdownRequested() || session.villageEntry()
                || session.stageRoom().combat().toughness()!=engine) {
                engine.scheduleStopped(epoch);if(handle[0]!=null)handle[0].cancel(false);return;
            }
            for(var value:engine.drain(System.nanoTime())) for(Packet packet:frames(value)) context.sendPacket(session,packet);
        };
        handle[0]=loop.scheduleAtFixedRate(tick,0,100,TimeUnit.MILLISECONDS);
    }
}
