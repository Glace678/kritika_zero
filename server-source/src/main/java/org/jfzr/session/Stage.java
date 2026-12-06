package org.jfzr.session;

public enum Stage {
  WORLD_STATUS("worldstatus", 39038),
  GATEWAY("gateway", 39036),
  GAME("game", 39035);

  private final String label;
  private final int defaultPort;

  private Stage(String nullxx, int nullxxx) {
    this.label = nullxx;
    this.defaultPort = nullxxx;
  }

  public String label() {
    return this.label;
  }

  public int defaultPort() {
    return this.defaultPort;
  }
}
