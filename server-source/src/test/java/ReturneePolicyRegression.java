/*
 * 【模块职责】验证真实回归配置的只读入口、物品对账及现有登录面板码字。
 * 【上游入口与下游输出】输入只读原版资产与审核后副本，合成单条礼品目录与虚拟面板，不创建玩家。
 * 【线程模型与不变量】每个 JVM 使用独立目录，SQLite 测试表只含物品键，不使用实际账号连接。
 * 【安全修改指南（供人类与轻量 AI 阅读）】面板两个状态是线格式测试，不表示获得资格、礼品或日疲劳。
 */
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.jfzr.data.ReturneePolicyAudit;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.PacketReader;
import org.xml.sax.SAXParseException;

public final class ReturneePolicyRegression {
  private static final LocalDateTime FIXED = LocalDateTime.of(2026, 12, 18, 8, 30);
  private static final String WELCOME = "CN_Returnee_WelcomeBox_01_A_Bind";

  private static void check(boolean result, String reason) {
    if (!result) {
      throw new AssertionError(reason);
    }
  }

  private static byte[] panel(LoginProtocolCodec.Returnee returnee) {
    var day = new LoginProtocolCodec.Attendance(0, 0, 0);
    var vip = new LoginProtocolCodec.Vip(0, 0, "", "", "", false);
    return LoginProtocolCodec.logOn(new LoginProtocolCodec.LogOn(
        0, "fixture", 0, 0, 0, false, false, false, false, "world", "one", "", 77,
        returnee, false, 0, 0, 0, 0, "", 0, 0, "", "", vip, day, day, Map.of(), 0, 0, 0, 0,
        Map.of(), List.of(), 0, false));
  }

  private static void wide(PacketReader reader) {
    int units = reader.u16();
    check(units >= 1, "bad text length");
    reader.bytes((units - 1) * 2);
    check(reader.u16() == 0, "bad text terminator");
  }

  private static void wire(LoginProtocolCodec.Returnee flags) {
    var read = new PacketReader(panel(flags));
    check(read.u32() == 0, "logon result");
    wide(read);
    check(read.u32() == 0 && read.u32() == 0 && read.u32() == 0, "front scalars");
    check(read.u32() == 0, "front flags");
    wide(read);
    wide(read);
    wide(read);
    check(read.u64() == 77, "fixture account");
    check(read.u16() == 37632 && read.u16() == 36892, "native ReturneeInfo");
    int enabled = 0;
    if (flags.isReturnee()) {
      enabled = 1;
    }
    check(read.u8() == enabled, "returnee flag");
    check(read.u16() == 61409 && read.u16() == 30425, "native expiration tag");
    check(read.u64() == flags.returnExpiration() && read.u32() == flags.returneeGrade(), "expiry and grade");
    check(read.u32() == flags.yesterdayFatigueUsed() && read.u32() == flags.returnAttendCount(), "counts");
    check(read.u32() == flags.returneeFatigueSeedGrade()
        && read.u32() == flags.leaveDays(), "seed and leave days");
    check(read.u8() == 0 && read.u16() == 15175, "membership fields remain in place");
  }

  private static void policy(Path xml) throws Exception {
    var policy = ReturneePolicyAudit.read(xml);
    var grade = policy.grades().get(1);
    check(policy.enabled() && policy.grades().size() == 1, "original grade count");
    check(policy.experienceRate() == .2 && policy.extraItems() == 2, "original stage bonuses");
    check(policy.migrationGrade() == 1 && grade.absenceDays() == 28 && grade.durationDays() == 14,
        "native inactivity is not 7 days");
    check(grade.welcome().equals(new ReturneePolicyAudit.Gift(WELCOME, 1)), "exact welcome");
    check(grade.bands().size() == 3 && grade.attendance().size() == 14, "original schedules");
    check(policy.fatigueSeeds().size() == 3
        && policy.fatigueSeeds().values().stream().allMatch(seed -> seed.size() == 6), "original seed rewards");
    long expiration = LoginProtocolCodec.appleMicroseconds(FIXED.plusDays(grade.durationDays()));
    wire(new LoginProtocolCodec.Returnee(false, 0, 0, 0, 0, 0, 0));
    // Nonzero values distinguish field ordering. This is a DTO example, never an account mutation.
    wire(new LoginProtocolCodec.Returnee(true, expiration, 1, 49, 3, 2, 28));
  }

  private static void rejected(Path original) throws Exception {
    try {
      ReturneePolicyAudit.read(original);
      throw new AssertionError("original malformed source silently accepted");
    } catch (SAXParseException expected) {
      check(expected.getLineNumber() == 148, "unexpected original failure");
    }
  }

  private static Path staticExample(Path work) throws Exception {
    Path path = work.resolve("ItemList.db");
    byte[] text = WELCOME.getBytes(StandardCharsets.UTF_16LE);
    ByteBuffer payload = ByteBuffer.allocate(text.length + 8).order(ByteOrder.LITTLE_ENDIAN);
    payload.putShort((short) 23).putInt(WELCOME.length() + 1).put(text).putShort((short) 0);
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE ItemList(Hash INTEGER PRIMARY KEY,SerializedBinary BLOB)");
      try (var put = connection.prepareStatement("INSERT INTO ItemList VALUES (?,?)")) {
        put.setInt(1, ItemHash.of(WELCOME));
        put.setBytes(2, payload.array());
        put.executeUpdate();
      }
    }
    return path;
  }

  private static void evidence(Path xml, Path items, int expected) throws Exception {
    var capture = new ByteArrayOutputStream();
    try (var out = new PrintStream(capture, true, StandardCharsets.UTF_8)) {
      ReturneePolicyAudit.inspect(xml, items, out);
    }
    String receipt = capture.toString(StandardCharsets.UTF_8);
    String matching = "verified_static_gifts=" + expected + "/21";
    check(receipt.lines().anyMatch(matching::equals), "exact gift check");
    check(receipt.contains("verified_offline_clock=false")
        && receipt.contains("eligibility_or_rewards_changed=false"), "static evidence overstated");
  }

  public static void main(String[] args) throws Exception {
    Path original = Path.of(args[0]);
    Path reviewed = Path.of(args[1]);
    Path realItems = Path.of(args[2]);
    Path work = Files.createTempDirectory(Path.of(args[3]).toRealPath(), "returnee-test-");
    rejected(original);
    policy(reviewed);
    evidence(reviewed, realItems, 0);
    evidence(reviewed, staticExample(work), 1);
    System.out.println("ReturneePolicyRegression: malformed source rejected; native panel both states; "
        + "21 references audited with positive static item control; no eligible accounts or rewards");
  }
}
