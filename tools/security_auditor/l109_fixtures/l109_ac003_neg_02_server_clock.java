public class L109Ac003Neg02ServerClock {
    private long lastCastTime;

    public void recordServerCast(CastPayload payload) {
        // payload.getTimestamp() is only logged, server clock is authoritative
        long now = System.currentTimeMillis();
        validateTimestamp(payload.getTimestamp(), now);
        lastCastTime = now;
    }
}
