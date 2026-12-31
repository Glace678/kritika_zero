// Synthetic L109 fixture: AC-005 positive (float[] position sync without isFiniteVec3)
public final class L109_ac005_pos_vec3_pos_sync {
  interface SessionLike {
    void scenePosition(float[] pos);
  }

  public static void recordPositionSync(SessionLike session, float[] pos) {
    if (pos == null || pos.length < 3) {
      return;
    }
    session.scenePosition(pos);
  }
}
