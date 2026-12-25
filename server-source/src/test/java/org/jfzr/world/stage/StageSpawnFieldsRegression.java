package org.jfzr.world.stage;

import java.io.StringReader;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/** The stage parser must keep the first direct field even if later duplicates are nonempty. */
public final class StageSpawnFieldsRegression {
  private StageSpawnFieldsRegression() {}

  public static void main(String[] ignored) throws Exception { run(); }

  static void run() throws Exception {
    String fields = "<Position value='  (1,2)  '/><Direction value='(0,0,1)'/><NpcId value='One'/>";
    var simple = StageSpawnFields.read(xml(fields));
    require(!simple.duplicateGeometry() && simple.position().equals("(1,2)")
        && simple.direction().equals("(0,0,1)") && simple.requiredNpc().equals("One"), "direct fields");
    require(simple.action().isEmpty() && simple.location().isEmpty() && simple.team().isEmpty(), "defaults");
    var dup = StageSpawnFields.read(xml(fields + "<Position value='(9,8)'/><Direction value='(0,1,0)'/>"
        + "<NpcId value='Two'/><TeamId value=''/><TeamId value='Late'/><DefaultActionId value='Idle'/>"
        + "<nested><LocationId value='not-direct'/></nested>"));
    require(dup.duplicateGeometry() && dup.position().equals(simple.position())
        && dup.direction().equals(simple.direction()) && dup.requiredNpc().equals("One"), "first wins");
    require(dup.team().isEmpty() && dup.action().equals("Idle") && dup.location().isEmpty(), "first blank/nested");
    try {
      StageSpawnFields.read(xml("<Position value=''/>" + fields));
      throw new AssertionError("the first blank position was replaced by a later position");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().equals("Missing or blank Position"), "specific rejection");
    }
  }
  private static Element xml(String fields) throws Exception {
    var builder = DocumentBuilderFactory.newInstance().newDocumentBuilder();
    return builder.parse(new InputSource(new StringReader("<item>" + fields + "</item>"))).getDocumentElement();
  }
  private static void require(boolean ok, String label) {
    if (!ok) throw new AssertionError(label);
  }
}
