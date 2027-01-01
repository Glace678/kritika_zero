// 【模块职责】按房间运动样本驱动有界浅水计算块。
// 【上游入口与下游输出】WaterZoneInteractionService 提交时钟、位置和冲量，读取水面法向与反应。
// 【线程模型与不变量】由房间线程调用；容量、推进时长和工作量受限，无后台计时器。
// 【安全修改指南（供人类与轻量 AI 阅读）】改块回收或推进预算，测试离开重入与并行房间隔离。

package org.jfzr.physics.fluid;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Event;
import org.jfzr.physics.WaterZoneInteractionService.Zone;

/**
 * Experimental per-room, movement-driven SWE adapter. World horizontal axes are game x/z
 * (metres). The actor impulse is bounded and derived from the authoritative position sample.
 * Finite capacity, time caps and explicit snapshots bound the amount of work in this feature.
 * Call on the room thread: there is no internal timer, background task, or protocol mutation.
 */
public final class LiveWaterPatches {
    private static final int WINDOW_SIZE = 64;
    private static final int MAX_PATCHES = 4;
    private static final int MAX_OUTPUT_SAMPLES = 256;
    private static final int MAX_CFL_SUBSTEPS = 4;
    private static final long MIN_ADVANCE_NANOS = 16_666_667;
    private static final long KEEP_ALIVE_NANOS = 3_000_000_000L;
    private static final double MAX_ELAPSED_SECONDS = 0.075;
    private static final double PATCH_DENSITY = 1000.0;
    private static final double ESTIMATED_ACTOR_MASS = 80.0;
    private static final double MAX_CONTACT_SPEED = 12.0;
    private static final double MAX_REACTION_DELTA_SPEED = 6.0;
    private static final double CONTACT_DRY_DEPTH = 1e-8;
    private final NavTerrain terrain;
    private final int capacity;
    private final long minResidencyNanos;
    private final Map<NavTerrain.Window, Resident> residents = new LinkedHashMap<>(MAX_PATCHES, 0.75f, false);
    private boolean clockInitialized;
    private long lastAdvance;
    private long totalSubsteps;
    private long evictions;
    private double discardedSeconds;

    private static final class Resident {
        final NavTerrain.Patch patch;
        final double drag;
        long lastContact;

        Resident(NavTerrain.Patch patch, double drag, long nowNanos) {
            this.patch = patch;
            this.drag = drag;
            lastContact = nowNanos;
        }
    }

    public record NormalSample(NavTerrain.LayerKey layer, double x, double z, double height,
            double depth, WaterInteraction.Normal normal) {
    }

    public record ContactResult(WaterInteraction.Exchange exchange, NormalSample sample) {
    }

    public record RuntimeStats(int residentPatches, long totalSubsteps, long evictions,
            double discardedPatchSeconds) {
    }

    private record CellAddress(int x, int y) {
    }

    public LiveWaterPatches(NavTerrain terrain, int capacity) {
        this(terrain, capacity, 0L);
    }

    public LiveWaterPatches(NavTerrain terrain, int capacity, long minResidencyNanos) {
        if (terrain == null || capacity < 1 || capacity > MAX_PATCHES) {
            throw new IllegalArgumentException("Expected read-only terrain and a capacity of one to four patches");
        }
        if (minResidencyNanos < 0L) {
            throw new IllegalArgumentException("Expected non-negative minimum patch residency");
        }
        this.terrain = terrain;
        this.capacity = capacity;
        this.minResidencyNanos = minResidencyNanos;
    }

    /**
     * Advance once per room update opportunity, not once per actor. Old or duplicate timestamps
     * do not advance. Unprocessed time is deliberately discarded and counted, never simulated
     * later in a runaway catch-up loop.
     */
    public void advance(long nowNanos) {
        if (!clockInitialized) {
            lastAdvance = nowNanos;
            clockInitialized = true;
            return;
        }
        long elapsed = nowNanos - lastAdvance;
        if (elapsed < MIN_ADVANCE_NANOS) {
            return;
        }
        lastAdvance = nowNanos;
        double seconds = elapsed * 1e-9;
        Iterator<Resident> iterator = residents.values().iterator();
        while (iterator.hasNext()) {
            Resident resident = iterator.next();
            if (nowNanos - resident.lastContact > KEEP_ALIVE_NANOS
                    || !advancePatch(resident, seconds)) {
                iterator.remove();
                evictions++;
            }
        }
    }

    private boolean advancePatch(Resident resident, double elapsed) {
        ShallowWater water = resident.patch.water();
        double remaining = Math.min(elapsed, MAX_ELAPSED_SECONDS);
        discardedSeconds += elapsed - remaining;
        for (int step = 0; step < MAX_CFL_SUBSTEPS && remaining > 1e-9; step++) {
            double dt;
            try {
                dt = water.step(Math.min(remaining, 1.0 / 60.0));
            } catch (ArithmeticException ex) {
                water.dissipate(1e6, 1.0);
                discardedSeconds += Math.max(0.0, remaining);
                return false;
            }
            water.dissipate(resident.drag, dt);
            remaining -= dt;
            totalSubsteps++;
        }
        discardedSeconds += Math.max(0.0, remaining);
        return true;
    }

    /** A single, opposite SI impulse is applied to the observed actor velocity, never to a packet. */
    public static Vec reactedVelocity(Vec velocity, ContactResult contact) {
        if (velocity == null || contact == null || contact.exchange() == null) {
            return velocity;
        }
        WaterInteraction.Exchange impulse = contact.exchange();
        double dvx = impulse.reactionX() / ESTIMATED_ACTOR_MASS;
        double dvz = impulse.reactionY() / ESTIMATED_ACTOR_MASS;
        if (!Double.isFinite(dvx) || !Double.isFinite(dvz)) {
            return velocity;
        }
        double deltaSpeed = Math.hypot(dvx, dvz);
        if (!Double.isFinite(deltaSpeed)) {
            return velocity;
        }
        if (deltaSpeed > MAX_REACTION_DELTA_SPEED) {
            double scale = MAX_REACTION_DELTA_SPEED / deltaSpeed;
            dvx *= scale;
            dvz *= scale;
        }
        double nextX = velocity.x() + dvx;
        double nextZ = velocity.z() + dvz;
        if (!Double.isFinite(nextX) || !Double.isFinite(nextZ)) {
            return velocity;
        }
        double inputPlanar = velocity.planar();
        double candidatePlanar = Math.hypot(nextX, nextZ);
        if (!Double.isFinite(candidatePlanar)) {
            return velocity;
        }
        if (candidatePlanar > inputPlanar) {
            if (inputPlanar == 0.0) {
                return new Vec(0.0, velocity.y(), 0.0);
            }
            double scale = inputPlanar / candidatePlanar;
            nextX *= scale;
            nextZ *= scale;
            if (Math.hypot(nextX, nextZ) > inputPlanar) {
                nextX = Math.nextAfter(nextX, 0.0);
                nextZ = Math.nextAfter(nextZ, 0.0);
            }
        }
        return new Vec(nextX, velocity.y(), nextZ);
    }

    /** Produces an optional reaction/splash; the caller chooses whether to consume the reaction. */
    public Optional<ContactResult> onEvent(Event event, Zone zone, Vec velocity, long nowNanos) {
        if (event == null || zone == null || velocity == null || !zone.contains(event.point())
                || !("enter".equals(event.state()) || "step".equals(event.state()))) {
            return Optional.empty();
        }
        return contact(zone, event.point(), velocity, actionFor(velocity), nowNanos);
    }

    /** Use only with a server-authorized ability/contact and already validated position. */
    public Optional<ContactResult> contact(Zone zone, Vec point, Vec velocity, WaterInteraction.Action action,
            long nowNanos) {
        if (zone == null || point == null || velocity == null || action == null || !zone.wade(point)) {
            return Optional.empty();
        }
        double speed = Math.hypot(velocity.x(), velocity.z());
        if (speed == 0.0) {
            return Optional.empty();
        }
        Optional<NavTerrain.LocatedCell> located = terrain.locateZone(zone, WINDOW_SIZE, WINDOW_SIZE);
        if (located.isEmpty()) {
            return Optional.empty();
        }
        NavTerrain.Window window = located.get().window();
        double[] clampedVelocity = clampHorizontalVelocity(velocity.x(), velocity.z());
        if (clampedVelocity == null) {
            return Optional.empty();
        }
        CellAddress address = new CellAddress(located.get().localX(), located.get().localY());
        Resident resident = resolveWetResident(window, address, zone.drag(), nowNanos);
        if (resident == null) {
            return Optional.empty();
        }
        WaterInteraction.Exchange exchange = WaterInteraction.contact(resident.patch.water(), address.x(),
                address.y(), action, ESTIMATED_ACTOR_MASS, clampedVelocity[0],
                clampedVelocity[1], PATCH_DENSITY);
        WaterInteraction.Splash translated = translate(exchange.splash(), resident.patch);
        WaterInteraction.Exchange worldExchange = new WaterInteraction.Exchange(
                exchange.reactionX(), exchange.reactionY(), exchange.fluidWorkJoules(), translated);
        return Optional.of(new ContactResult(worldExchange, normalSample(resident.patch, address)));
    }

    private long effectiveNow(long nowNanos) {
        if (clockInitialized && lastAdvance - nowNanos > 0L) {
            return lastAdvance;
        }
        return nowNanos;
    }

    private static long monotonicMax(long current, long candidate) {
        return candidate - current > 0L ? candidate : current;
    }

    private static double[] clampHorizontalVelocity(double vx, double vz) {
        if (!Double.isFinite(vx) || !Double.isFinite(vz)) {
            throw new IllegalArgumentException("Invalid contact velocity");
        }
        double maxAbs = Math.max(Math.abs(vx), Math.abs(vz));
        if (maxAbs == 0.0) {
            return null;
        }
        if (maxAbs > MAX_CONTACT_SPEED) {
            double nx = vx / maxAbs;
            double nz = vz / maxAbs;
            double norm = Math.hypot(nx, nz);
            return new double[] {(nx / norm) * MAX_CONTACT_SPEED, (nz / norm) * MAX_CONTACT_SPEED};
        }
        double speed = Math.hypot(vx, vz);
        if (speed > MAX_CONTACT_SPEED) {
            double scale = MAX_CONTACT_SPEED / speed;
            return new double[] {vx * scale, vz * scale};
        }
        return new double[] {vx, vz};
    }

    private Map.Entry<NavTerrain.Window, Resident> oldestEntry() {
        Map.Entry<NavTerrain.Window, Resident> oldest = null;
        for (Map.Entry<NavTerrain.Window, Resident> entry : residents.entrySet()) {
            if (oldest == null || entry.getValue().lastContact - oldest.getValue().lastContact < 0L) {
                oldest = entry;
            }
        }
        return oldest;
    }

    private Resident resolveWetResident(NavTerrain.Window window, CellAddress address, double drag, long nowNanos) {
        long contactTime = effectiveNow(nowNanos);
        Resident resident = residents.get(window);
        if (resident != null) {
            if (!wet(resident.patch.water(), address)) {
                return null;
            }
            resident.lastContact = monotonicMax(resident.lastContact, contactTime);
            return resident;
        }
        if (isEvictionProtected(nowNanos)) {
            return null;
        }
        NavTerrain.Patch candidate = terrain.open(window);
        if (!wet(candidate.water(), address)) {
            return null;
        }
        Resident admitted = new Resident(candidate, drag, contactTime);
        admit(window, admitted);
        return admitted;
    }

    private boolean isEvictionProtected(long nowNanos) {
        if (minResidencyNanos <= 0L || residents.size() < capacity) {
            return false;
        }
        Resident oldest = oldestEntry().getValue();
        return effectiveNow(nowNanos) - oldest.lastContact < minResidencyNanos;
    }

    private void admit(NavTerrain.Window window, Resident resident) {
        if (residents.size() == capacity) {
            Map.Entry<NavTerrain.Window, Resident> oldest = oldestEntry();
            if (oldest != null) {
                residents.remove(oldest.getKey());
                evictions++;
            }
        }
        residents.put(window, resident);
    }

    private static WaterInteraction.Splash translate(WaterInteraction.Splash splash, NavTerrain.Patch patch) {
        return new WaterInteraction.Splash(patch.x() + splash.x(), splash.vertical(), patch.z() + splash.y(),
                splash.vx(), splash.vy(), splash.upwardVelocity());
    }

    private static WaterInteraction.Action actionFor(Vec velocity) {
        if (velocity.planar() >= 3.5) {
            return WaterInteraction.Action.SLIDE;
        }
        return WaterInteraction.Action.STEP;
    }

    /** Samples a resident patch only. No new tile is allocated on a renderer lookup. */
    public Optional<NormalSample> sample(Zone zone, Vec point) {
        if (zone == null || point == null || !zone.contains(point)) {
            return Optional.empty();
        }
        Optional<NavTerrain.LocatedCell> located = terrain.locateZone(zone, WINDOW_SIZE, WINDOW_SIZE);
        if (located.isEmpty()) {
            return Optional.empty();
        }
        Resident resident = residents.get(located.get().window());
        if (resident == null) {
            return Optional.empty();
        }
        CellAddress address = new CellAddress(located.get().localX(), located.get().localY());
        if (!wet(resident.patch.water(), address)) {
            return Optional.empty();
        }
        return Optional.of(normalSample(resident.patch, address));
    }

    /** Immutable, bounded visual snapshot. A request cannot force a full room grid or create a patch. */
    public List<NormalSample> snapshot(int maxSamples) {
        if (maxSamples < 0 || maxSamples > MAX_OUTPUT_SAMPLES) {
            throw new IllegalArgumentException("Snapshot budget must be 0..256 samples");
        }
        List<NormalSample> output = new ArrayList<>(maxSamples);
        for (Resident resident : residents.values()) {
            collect(resident.patch, maxSamples, output);
            if (output.size() == maxSamples) {
                break;
            }
        }
        return List.copyOf(output);
    }

    private static void collect(NavTerrain.Patch patch, int limit, List<NormalSample> output) {
        ShallowWater water = patch.water();
        for (int y = 0; y < water.height() && output.size() < limit; y++) {
            for (int x = 0; x < water.width() && output.size() < limit; x++) {
                CellAddress address = new CellAddress(x, y);
                if (wet(water, address)) {
                    output.add(normalSample(patch, address));
                }
            }
        }
    }

    public RuntimeStats stats() {
        return new RuntimeStats(residents.size(), totalSubsteps, evictions, discardedSeconds);
    }

    public void clear() {
        residents.clear();
        clockInitialized = false;
        lastAdvance = 0L;
        totalSubsteps = 0;
        evictions = 0;
        discardedSeconds = 0.0;
    }

    private static boolean wet(ShallowWater water, CellAddress address) {
        return address.x() >= 0 && address.x() < water.width() && address.y() >= 0 && address.y() < water.height()
                && water.active(address.x(), address.y())
                && water.cell(address.x(), address.y()).depth() > CONTACT_DRY_DEPTH;
    }

    private static NormalSample normalSample(NavTerrain.Patch patch, CellAddress address) {
        ShallowWater water = patch.water();
        ShallowWater.Cell cell = water.cell(address.x(), address.y());
        return new NormalSample(patch.layer(), patch.x() + (address.x() + 0.5) * water.cellWidth(),
                patch.z() + (address.y() + 0.5) * water.cellHeight(),
                cell.elevation() + cell.depth(), cell.depth(),
                WaterInteraction.normal(water, address.x(), address.y()));
    }
}
