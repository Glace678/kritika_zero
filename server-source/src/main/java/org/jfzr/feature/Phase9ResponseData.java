package org.jfzr.feature;

import java.util.*;

/** One request only. Discard on rollback. In particular, capture consumed rows before deletion. */
final class Phase9ResponseData {
  record Soul(long id, long owner, String kind, int level, boolean identified, boolean equipped) {}

  record Cube(int index, int grade, String stat, float value) {}

  record Pet(long serial, String id, int level, long ready, boolean repeat) {}

  String crest = "";
  int points, group;
  final List<Soul> added = new ArrayList<>();
  final List<Soul> deleted = new ArrayList<>();
  final List<Cube> cubes = new ArrayList<>();
  final Map<String, Float> forceOptions = new TreeMap<>();
  final Map<String, Float> currentForce = new TreeMap<>();
  boolean forceSaved;
  Phase9Auction.View market = Phase9Auction.View.none();
  Pet pet;
}
