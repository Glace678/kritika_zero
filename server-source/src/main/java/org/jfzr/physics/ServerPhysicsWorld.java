package org.jfzr.physics;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import org.jfzr.physics.SweptColliderCCD.Box;

public final class ServerPhysicsWorld {
    public record Response(Vec position,Vec velocity,int hit) {}
    private final List<Box> solids;
    private final WaterZoneInteractionService water;
    private final ArrayDeque<WaterZoneInteractionService.Event> recent=new ArrayDeque<>();
    private final Map<Integer,Vec> positions=new HashMap<>();
    private final boolean enabled;
    private static final Vec HULL=new Vec(.2,.35,.2);
    public ServerPhysicsWorld(boolean enabled,List<Box> obstacles,List<WaterZoneInteractionService.Zone> zones,
                              boolean drag, Consumer<WaterZoneInteractionService.Event> listener) {
        this.enabled=enabled;
        this.solids=List.copyOf(obstacles);
        this.water=new WaterZoneInteractionService(zones,drag,event->{
            if (recent.size()==96) recent.removeFirst();
            recent.addLast(event);
            listener.accept(event);
        });
    }
    public static ServerPhysicsWorld configured() {
        if (!Boolean.getBoolean("jfzr.p9.physics")) return new ServerPhysicsWorld(false,List.of(),List.of(),false,e->{});
        String path=System.getProperty("jfzr.p9.waterNav","");
        try {
            var zones=path.isBlank()?List.<WaterZoneInteractionService.Zone>of():
                    WaterZoneInteractionService.load(Path.of(path));
            return new ServerPhysicsWorld(true,List.of(),zones,Boolean.getBoolean("jfzr.p9.drag"),
                    event->org.slf4j.LoggerFactory.getLogger(ServerPhysicsWorld.class).debug("water {}",event));
        } catch (Exception ex) {
            throw new IllegalArgumentException("invalid p9 water nav",ex);
        }
    }
    public boolean enabled() { return enabled; }
    public synchronized Response observe(int actor,String map,Vec target,long now) {
        if (!enabled) return new Response(target,Vec.ZERO,-1);
        Vec p=positions.getOrDefault(actor,target);
        Vec move=target.minus(p);
        var hit=SweptColliderCCD.first(p,move,HULL,solids);
        if (hit!=null) target=p.add(move.scale(Math.max(0,hit.t()-1e-6)));
        var sample=water.update(actor,map,target,now);
        positions.put(actor,sample.point());
        return new Response(sample.point(),sample.velocity(),hit==null?-1:hit.id());
    }
    public synchronized List<WaterZoneInteractionService.Event> drain() {
        var result=List.copyOf(recent);recent.clear();return result;
    }
    public synchronized boolean canFish(int actor,long now) { return enabled && water.canFish(actor,now); }
    public synchronized void remove(int actor) { positions.remove(actor);water.forget(actor); }
    public synchronized void clear() { positions.clear();water.clear();recent.clear(); }
}
