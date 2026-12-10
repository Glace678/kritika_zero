package org.jfzr.protocol.p5;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.p5.P5FeatureSchema;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/**
 * Lightweight isolated SQLite (< 256 KiB) + GameContext + EmbeddedChannel test fixture
 * for Phase 5 protocol unit tests and defensive robustness harnesses.
 * Never copies or touches the 866 MiB runtime jfzr.db.
 */
public final class P5TestFixture implements AutoCloseable {

    private final Path tempDbPath;
    private final Database database;
    private final GameContext gameContext;
    private final EmbeddedChannel authChannel;
    private final EmbeddedChannel unauthChannel;
    private final Session authSession;
    private final Session unauthSession;

    private P5TestFixture(
            Path tempDbPath,
            Database database,
            GameContext gameContext,
            EmbeddedChannel authChannel,
            EmbeddedChannel unauthChannel,
            Session authSession,
            Session unauthSession
    ) {
        this.tempDbPath = tempDbPath;
        this.database = database;
        this.gameContext = gameContext;
        this.authChannel = authChannel;
        this.unauthChannel = unauthChannel;
        this.authSession = authSession;
        this.unauthSession = unauthSession;
    }

    public static P5TestFixture create() throws Exception {
        Path dbPath = Files.createTempFile("kritika_p5_test_", ".sqlite");
        SoloBalance balance = SoloBalance.from(new Properties());
        Database db = new Database(dbPath.toAbsolutePath().toString(), balance);
        db.applySchema();
        try (Connection initConn = db.open()) {
            seedMinimalBaselineTables(initConn);
        }
        P5FeatureSchema.ensureSchema(db);

        ServerConfig cfg = instantiateServerConfig(dbPath);
        GameContext ctx = instantiateGameContext(cfg, db);

        EmbeddedChannel authCh = new EmbeddedChannel();
        EmbeddedChannel unauthCh = new EmbeddedChannel();

        Stage activeStage = resolveStage("GAME", true);
        Stage preAuthStage = resolveStage("CONNECTED", false);

        Session authenticated = new Session("p5-auth-1", authCh, activeStage);
        authenticated.account("p5tester");
        authenticated.accountId(101L);
        authenticated.characterId(1001);
        authenticated.playerSelected(true);
        authenticated.playerSerial(77001);
        authenticated.villageEntry(true);
        authenticated.currentStage("Ep01Village01");

        Session unauthenticated = new Session("p5-unauth-0", unauthCh, preAuthStage);

        return new P5TestFixture(dbPath, db, ctx, authCh, unauthCh, authenticated, unauthenticated);
    }

    private static void seedMinimalBaselineTables(Connection conn) throws Exception {
        String[] statements = new String[]{
                """
                CREATE TABLE IF NOT EXISTS account (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    login TEXT NOT NULL UNIQUE,
                    password_hash TEXT NOT NULL DEFAULT '',
                    publisher TEXT NOT NULL DEFAULT 'tencent',
                    banned INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL DEFAULT (datetime('now')),
                    last_login_at TEXT,
                    cash_point INTEGER NOT NULL DEFAULT 0,
                    bound_cash_point INTEGER NOT NULL DEFAULT 0,
                    daily_time TEXT
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS game_character (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_id INTEGER NOT NULL,
                    slot_index INTEGER NOT NULL,
                    name TEXT NOT NULL,
                    class_id INTEGER NOT NULL DEFAULT 6,
                    level INTEGER NOT NULL DEFAULT 75,
                    exp INTEGER NOT NULL DEFAULT 0,
                    gold INTEGER NOT NULL DEFAULT 0,
                    dia INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL DEFAULT (datetime('now')),
                    updated_at TEXT NOT NULL DEFAULT (datetime('now')),
                    gender INTEGER NOT NULL DEFAULT 0,
                    part_head INTEGER NOT NULL DEFAULT 0,
                    part_upper INTEGER NOT NULL DEFAULT 0,
                    part_lower INTEGER NOT NULL DEFAULT 0,
                    part_hand INTEGER NOT NULL DEFAULT 0,
                    part_foot INTEGER NOT NULL DEFAULT 0,
                    part_face INTEGER NOT NULL DEFAULT 0,
                    part_eye INTEGER NOT NULL DEFAULT 0,
                    color_head INTEGER NOT NULL DEFAULT 0,
                    color_upper INTEGER NOT NULL DEFAULT 0,
                    color_lower INTEGER NOT NULL DEFAULT 0,
                    color_hand INTEGER NOT NULL DEFAULT 0,
                    color_foot INTEGER NOT NULL DEFAULT 0,
                    color_face INTEGER NOT NULL DEFAULT 0,
                    color_eye INTEGER NOT NULL DEFAULT 0,
                    delete_at TEXT
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS character_inventory (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    character_id INTEGER NOT NULL,
                    slot_key INTEGER NOT NULL DEFAULT 0,
                    slot_index INTEGER NOT NULL,
                    item_serial INTEGER NOT NULL,
                    item_serial_hi INTEGER DEFAULT 0,
                    item_id TEXT NOT NULL,
                    item_row_id INTEGER DEFAULT 0,
                    grade TEXT DEFAULT 'RARE',
                    durability REAL DEFAULT 100,
                    stack_count INTEGER DEFAULT 1,
                    equipped INTEGER DEFAULT 0,
                    enhance_level INTEGER NOT NULL DEFAULT 0,
                    tab INTEGER NOT NULL DEFAULT 0
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS equipment_slot_map (
                    slot TEXT PRIMARY KEY,
                    equip_tab TEXT NOT NULL,
                    tab_index INTEGER NOT NULL,
                    slot_index INTEGER NOT NULL,
                    inventory_tab TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS character_equipment (
                    character_id INTEGER NOT NULL,
                    slot TEXT NOT NULL,
                    equip_id INTEGER NOT NULL,
                    instance_id INTEGER,
                    PRIMARY KEY (character_id, slot)
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS class_template (
                    class_type INT,
                    class_code TEXT,
                    name_cn TEXT
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS character_quest (
                    character_id INTEGER NOT NULL,
                    quest_id TEXT NOT NULL,
                    state TEXT NOT NULL DEFAULT 'ACCEPTED',
                    progress TEXT,
                    updated_at TEXT,
                    PRIMARY KEY (character_id, quest_id)
                )
                """,
                "INSERT OR REPLACE INTO account (id, login, cash_point) VALUES (101, 'p5tester', 5000)",
                "INSERT OR REPLACE INTO account (id, login, cash_point) VALUES (202, 'otheruser', 1000)",
                "INSERT OR REPLACE INTO class_template (class_type, class_code, name_cn) VALUES (6, 'THIEF', '天狼星')",
                "INSERT OR REPLACE INTO class_template (class_type, class_code, name_cn) VALUES (28, 'F_WARRIOR', '血妖姬')",
                "INSERT OR REPLACE INTO game_character (id, account_id, slot_index, name, class_id, level, gold) VALUES (1001, 101, 0, 'ProtoHero', 6, 75, 500000)",
                "INSERT OR REPLACE INTO game_character (id, account_id, slot_index, name, class_id, level, gold) VALUES (1002, 101, 1, 'AltMage', 6, 60, 100000)",
                "INSERT OR REPLACE INTO game_character (id, account_id, slot_index, name, class_id, level, gold) VALUES (2001, 202, 0, 'ShadowBlade', 28, 70, 250000)",
                "INSERT OR REPLACE INTO game_character (id, account_id, slot_index, name, class_id, level, gold) VALUES (2002, 202, 1, 'RivalFighter', 6, 65, 80000)",
                "INSERT OR REPLACE INTO equipment_slot_map (slot, equip_tab, tab_index, slot_index, inventory_tab, enabled) VALUES ('MAIN_WEAPON', 'EQUIP', 0, 0, 'EQUIP', 1)",
                "INSERT OR REPLACE INTO character_inventory (id, character_id, tab, slot_index, equipped, item_serial, item_serial_hi, item_id) VALUES (501, 1001, 0, -1, 1, 9001, 12, 'EQ_Weapon_Dagger_75')",
                "INSERT OR REPLACE INTO character_equipment (character_id, slot, equip_id, instance_id) VALUES (1001, 'MAIN_WEAPON', 71916, 501)",
                "INSERT OR REPLACE INTO character_inventory (id, character_id, tab, slot_index, equipped, item_serial, item_serial_hi, item_id) VALUES (502, 1001, 0, 3, 0, 9002, 12, 'EQ_Armor_Upper_75')",
                "INSERT OR REPLACE INTO character_inventory (id, character_id, tab, slot_index, equipped, item_serial, item_serial_hi, item_id) VALUES (503, 1001, 1, 2, 0, 9101, 15, 'Avatar_Head_Festival_01')",
                "INSERT OR REPLACE INTO character_inventory (id, character_id, tab, slot_index, equipped, item_serial, item_serial_hi, item_id) VALUES (504, 1001, 1, 5, 0, 9102, 15, 'Avatar_Upper_Festival_01')"
        };
        try (Statement stmt = conn.createStatement()) {
            for (String sql : statements) {
                stmt.execute(sql);
            }
        }
    }

    private static Stage resolveStage(String preferred, boolean preferLast) {
        Stage[] values = Stage.values();
        for (Stage st : values) {
            if (st.name().equalsIgnoreCase(preferred)) {
                return st;
            }
        }
        return preferLast ? values[values.length - 1] : values[0];
    }

    private static ServerConfig instantiateServerConfig(Path dbPath) throws Exception {
        RecordComponent[] components = ServerConfig.class.getRecordComponents();
        if (components != null && components.length > 0) {
            Class<?>[] paramTypes = new Class<?>[components.length];
            Object[] args = new Object[components.length];
            for (int idx = 0; idx < components.length; idx++) {
                RecordComponent rc = components[idx];
                paramTypes[idx] = rc.getType();
                args[idx] = defaultConfigArg(rc.getName(), rc.getType(), dbPath);
            }
            Constructor<ServerConfig> ctor = ServerConfig.class.getDeclaredConstructor(paramTypes);
            ctor.setAccessible(true);
            return ctor.newInstance(args);
        }
        Constructor<?> fallback = ServerConfig.class.getDeclaredConstructors()[0];
        fallback.setAccessible(true);
        Class<?>[] types = fallback.getParameterTypes();
        Object[] args = new Object[types.length];
        for (int idx = 0; idx < types.length; idx++) {
            args[idx] = defaultConfigArg("arg" + idx, types[idx], dbPath);
        }
        return (ServerConfig) fallback.newInstance(args);
    }

    private static Object defaultConfigArg(String name, Class<?> type, Path dbPath) {
        String lower = name.toLowerCase();
        if (type == String.class) {
            if (lower.contains("db")) {
                return dbPath.toAbsolutePath().toString();
            }
            if (lower.contains("host") || lower.contains("bind")) {
                return "127.0.0.1";
            }
            return "test";
        }
        if (type == Path.class) {
            return dbPath.toAbsolutePath();
        }
        if (type == int.class || type == Integer.class) {
            if (lower.contains("maxframe") || lower.contains("framesize")) {
                return 65535;
            }
            if (lower.contains("port")) {
                return 0;
            }
            return 1;
        }
        if (type == long.class || type == Long.class) {
            return 1000L;
        }
        if (type == boolean.class || type == Boolean.class) {
            return Boolean.FALSE;
        }
        if (type == double.class || type == Double.class) {
            return 1.0d;
        }
        if (type == ServerConfig.FrameMode.class) {
            return ServerConfig.FrameMode.FRAMED;
        }
        if (type.isEnum()) {
            return type.getEnumConstants()[0];
        }
        if (type == Properties.class) {
            return new Properties();
        }
        return null;
    }

    private static GameContext instantiateGameContext(ServerConfig cfg, Database db) throws Exception {
        for (Constructor<?> ctor : GameContext.class.getDeclaredConstructors()) {
            Class<?>[] params = ctor.getParameterTypes();
            if (params.length == 2 && params[0] == ServerConfig.class && params[1] == Database.class) {
                ctor.setAccessible(true);
                return (GameContext) ctor.newInstance(cfg, db);
            }
        }
        throw new IllegalStateException("Expected GameContext(ServerConfig, Database) constructor not found");
    }

    public Database database() {
        return database;
    }

    public GameContext context() {
        return gameContext;
    }

    public Session authSession() {
        return authSession;
    }

    public Session unauthSession() {
        return unauthSession;
    }

    public EmbeddedChannel authChannel() {
        return authChannel;
    }

    public EmbeddedChannel unauthChannel() {
        return unauthChannel;
    }

    public List<Packet> drainAuthPackets() {
        return drainChannelPackets(authChannel, gameContext.frameCodec());
    }

    public List<Packet> drainUnauthPackets() {
        return drainChannelPackets(unauthChannel, gameContext.frameCodec());
    }

    public static List<Packet> drainChannelPackets(EmbeddedChannel channel, FrameCodec codec) {
        List<Packet> packets = new ArrayList<>();
        Object msg;
        while ((msg = channel.readOutbound()) != null) {
            if (msg instanceof ByteBuf buf) {
                try {
                    byte[] raw = new byte[buf.readableBytes()];
                    buf.readBytes(raw);
                    int offset = 0;
                    while (offset < raw.length) {
                        byte[] remaining = Arrays.copyOfRange(raw, offset, raw.length);
                        FrameCodec.Decoded dec = codec.tryDecode(remaining, remaining.length);
                        if (dec == null || dec.frame() == null || dec.consumed() <= 0) {
                            break;
                        }
                        packets.add(dec.frame());
                        offset += dec.consumed();
                    }
                } finally {
                    buf.release();
                }
            } else if (msg instanceof Packet pkt) {
                packets.add(pkt);
            }
        }
        return packets;
    }

    @Override
    public void close() throws Exception {
        try {
            drainAuthPackets();
            drainUnauthPackets();
            authChannel.finishAndReleaseAll();
            unauthChannel.finishAndReleaseAll();
        } finally {
            try {
                gameContext.close();
            } catch (Exception ignored) {
            }
            try {
                database.close();
            } catch (Exception ignored) {
            }
            Files.deleteIfExists(tempDbPath);
            Files.deleteIfExists(Path.of(tempDbPath.toString() + "-wal"));
            Files.deleteIfExists(Path.of(tempDbPath.toString() + "-shm"));
        }
    }
}
