public class L109Ac003Pos03ClientTimestamp {
    private long lastCastTime;

    public void recordClientCast(CastPayload payload) {
        long ts = payload.getTimestamp();
        lastCastTime = ts;
    }
}
