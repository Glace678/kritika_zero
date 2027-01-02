-- JFZR 学习用服务端 —— 关系模型
-- 说明：这里只放“服务端自己拥有的”数据（账号/角色/会话）。
-- 游戏静态数据表（约190张）不在这里手写，由 SdbImporter 从客户端
-- Resource/Common/Database/*.xml 自动导入为 sdb_* 表。

CREATE TABLE IF NOT EXISTS account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    -- 点券（现金货币）：VIP/商城购买用；旧库字段名 cash_point
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT (datetime('now')),
    last_login_at  TEXT
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_account_login_nocase ON account(LOWER(login));

CREATE TABLE IF NOT EXISTS game_character (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    account_id    INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
    slot_index    INTEGER NOT NULL,
    name          TEXT    NOT NULL,
    class_id      INTEGER NOT NULL DEFAULT 0,
    level         INTEGER NOT NULL DEFAULT 1,
    exp           INTEGER NOT NULL DEFAULT 0,
    -- 货币：名称按客户端 Sdb 字段命名，未验证的字段一律留空而不是猜
    gold          INTEGER NOT NULL DEFAULT 0,
    dia           INTEGER NOT NULL DEFAULT 0,
    -- 原始角色数据块：在字段语义被逐项验证前，先整块保存，避免丢信息
    raw_blob      BLOB,
    -- 外观：7 个部件的材质 hash 与染色（来自角色数据帧 0x3FC6 的槽位数组）
    --   槽序固定：HEAD / UPPER / LOWER / HAND / FOOT / FACE / EYE
    --   hash 是客户端资源标识；color 是 0xRRGGBB（帧内按 R,G,B 三字节写出）
    part_head     INTEGER NOT NULL DEFAULT 0,
    part_upper    INTEGER NOT NULL DEFAULT 0,
    part_lower    INTEGER NOT NULL DEFAULT 0,
    part_hand     INTEGER NOT NULL DEFAULT 0,
    part_foot     INTEGER NOT NULL DEFAULT 0,
    part_face     INTEGER NOT NULL DEFAULT 0,
    part_eye      INTEGER NOT NULL DEFAULT 0,
    color_head    INTEGER NOT NULL DEFAULT 0,
    color_upper   INTEGER NOT NULL DEFAULT 0,
    color_lower   INTEGER NOT NULL DEFAULT 0,
    color_hand    INTEGER NOT NULL DEFAULT 0,
    color_foot    INTEGER NOT NULL DEFAULT 0,
    color_face    INTEGER NOT NULL DEFAULT 0,
    color_eye     INTEGER NOT NULL DEFAULT 0,
    -- 装备：0xDD48 帧的装备件数与数字 ID 列表（CSV，留空=无装备）
    -- 性别：1=男 / 2=女（库口径；客户端 wire 是 0=男 / 1=女，解析时已换算）
    gender        INTEGER NOT NULL DEFAULT 0,
    -- 软删除：删除冷静期截止时刻（ISO）；NULL = 正常。
    --   ★不是物理删除：角色行保留、仍随列表下发（0x3B88 带剩余秒数），超时后不再可见。
    delete_at     TEXT,
    created_at    TEXT    NOT NULL DEFAULT (datetime('now')),
    updated_at    TEXT    NOT NULL DEFAULT (datetime('now')),
    UNIQUE(account_id, slot_index)
);

CREATE INDEX IF NOT EXISTS idx_character_account ON game_character(account_id);

CREATE TABLE IF NOT EXISTS character_skill (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    skill_id TEXT NOT NULL,
    level INTEGER NOT NULL DEFAULT 1,
    source TEXT NOT NULL DEFAULT 'initial',
    created_at TEXT,
    updated_at TEXT,
    slot_order INTEGER,
    PRIMARY KEY (character_id,skill_id)
);

CREATE TABLE IF NOT EXISTS p12_character_skill_tab_snapshot (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    skill_tab_index INTEGER NOT NULL CHECK(skill_tab_index IN (0, 1)),
    skill_id TEXT NOT NULL,
    level INTEGER NOT NULL,
    source TEXT NOT NULL,
    slot_order INTEGER,
    updated_at TEXT,
    PRIMARY KEY (character_id, skill_tab_index, skill_id)
);

-- 观测到的上行/下行帧，用于回放与差分（可选功能，默认不写入）
CREATE TABLE IF NOT EXISTS observed_frame (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    direction   TEXT    NOT NULL,          -- C2S / S2C
    stage       TEXT    NOT NULL,          -- worldstatus / gateway / game
    peer        TEXT,
    opcode      INTEGER,
    body_len    INTEGER NOT NULL,
    payload     BLOB    NOT NULL,
    captured_at TEXT    NOT NULL DEFAULT (datetime('now'))
);

CREATE INDEX IF NOT EXISTS idx_frame_opcode ON observed_frame(direction, opcode);

-- SDB 导入台账：记录每张静态表来自哪个文件、导入了多少行、源文件哈希
CREATE TABLE IF NOT EXISTS import_meta (
    table_name   TEXT PRIMARY KEY,
    source_file  TEXT    NOT NULL,
    source_sha256 TEXT   NOT NULL,
    row_count    INTEGER NOT NULL,
    columns_json TEXT    NOT NULL,
    imported_at  TEXT    NOT NULL DEFAULT (datetime('now'))
);

-- opcode 登记表：内容来自逆向结果，未确认的必须留 NULL 并标注 status
CREATE TABLE IF NOT EXISTS opcode_registry (
    opcode       INTEGER PRIMARY KEY,
    name         TEXT    NOT NULL,
    direction    TEXT    NOT NULL DEFAULT 'C2S',
    status       TEXT    NOT NULL DEFAULT 'unverified', -- verified / unverified / guessed
    note         TEXT
);


-- =====================================================================
-- 角色关联表（2026-10-14 从旧库迁移，与 game_character.id 关联）
-- 说明：旧库以 characters.id 为中心，当前库以 game_character.id 为中心。
--       这些表承载「进度 / 属性 / VIP」三类角色扩展数据，是开始游戏与
--       VIP 系统的数据基础。character_id 一律 REFERENCES game_character(id)。
-- =====================================================================

-- 角色进度（进村/教程/引导）
CREATE TABLE IF NOT EXISTS character_progress (
    character_id    INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,
    enter_count     INTEGER NOT NULL DEFAULT 0,
    first_enter_at  TEXT,
    tutorial_done   INTEGER NOT NULL DEFAULT 0,
    tutorial_stage  TEXT,
    current_village TEXT NOT NULL DEFAULT 'Ep01Village01',
    pending_guides  TEXT NOT NULL DEFAULT '',
    last_enter_at   TEXT
);

-- 角色属性（数值型，key-value；与 character_status_def 关联）
CREATE TABLE IF NOT EXISTS character_status (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    status_key   TEXT    NOT NULL,
    value        REAL    NOT NULL DEFAULT 0,
    source       TEXT    NOT NULL DEFAULT 'default',
    PRIMARY KEY (character_id, status_key)
);

-- 属性定义（status_key → 类型/中文名/来源；全局，非按角色）
CREATE TABLE IF NOT EXISTS character_status_def (
    status_key   TEXT PRIMARY KEY,
    value_type   TEXT,
    cn_name      TEXT,
    source       TEXT
);

-- VIP（点券累计 / 到期 / 段位）
CREATE TABLE IF NOT EXISTS character_vip (
    character_id      INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,
    vip_point         INTEGER NOT NULL DEFAULT 0,
    update_time       TEXT,
    expire_time       TEXT,
    source            TEXT,
    vip_step          INTEGER NOT NULL DEFAULT 1,
    vip_step_level    INTEGER NOT NULL DEFAULT 1,
    vip_max_gain_point INTEGER NOT NULL DEFAULT 0,
    vip_start_time    TEXT
);

CREATE INDEX IF NOT EXISTS idx_status_character ON character_status(character_id);

CREATE TABLE IF NOT EXISTS character_quest (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    quest_id TEXT NOT NULL,
    state TEXT NOT NULL,
    state_num INTEGER,
    progress TEXT NOT NULL DEFAULT '',
    accepted_at TEXT,
    completed_at TEXT,
    source TEXT,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    on_notice INTEGER NOT NULL DEFAULT 0,
    notice_order INTEGER,
    PRIMARY KEY (character_id, quest_id)
);

CREATE TABLE IF NOT EXISTS character_quest_history (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    quest_id TEXT NOT NULL,
    state TEXT NOT NULL DEFAULT 'COMPLETED',
    reward TEXT,
    accepted_at TEXT,
    completed_at TEXT,
    submitted_at TEXT,
    source TEXT,
    archived_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (character_id, quest_id)
);

CREATE TABLE IF NOT EXISTS character_quest_objective (
    character_id INTEGER NOT NULL,
    quest_id TEXT NOT NULL,
    condition_type TEXT NOT NULL,
    condition_key TEXT NOT NULL,
    required_count INTEGER NOT NULL CHECK (required_count > 0),
    remaining_count INTEGER NOT NULL CHECK (remaining_count >= 0 AND remaining_count <= required_count),
    approved_stages TEXT NOT NULL,
    PRIMARY KEY (character_id, quest_id, condition_type, condition_key),
    FOREIGN KEY (character_id, quest_id) REFERENCES character_quest(character_id, quest_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS solo_run_performance(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,kills INTEGER NOT NULL,hits INTEGER NOT NULL,deaths INTEGER NOT NULL,score INTEGER NOT NULL,tier TEXT NOT NULL,PRIMARY KEY(character_id,run_id));
CREATE TABLE IF NOT EXISTS solo_clear_income(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,stage_id TEXT NOT NULL,tier TEXT NOT NULL,first_clear INTEGER NOT NULL,gold INTEGER NOT NULL,cash INTEGER NOT NULL,bound INTEGER NOT NULL,PRIMARY KEY(character_id,run_id));
CREATE INDEX IF NOT EXISTS idx_solo_clear_progress ON solo_clear_income(character_id,stage_id);
CREATE TABLE IF NOT EXISTS solo_revive_history(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,death_ordinal INTEGER NOT NULL,source TEXT NOT NULL,PRIMARY KEY(character_id,run_id,death_ordinal));
CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,character_id INTEGER NOT NULL,misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 10));
CREATE TABLE IF NOT EXISTS solo_runtime_policy(id INTEGER PRIMARY KEY CHECK(id=1),enabled INTEGER NOT NULL CHECK(enabled IN(0,1)));
-- Track 2. Escrow snapshots live outside the usable inventory; delivery tombstones prevent regrant.
CREATE TABLE IF NOT EXISTS track2_merchant_sale (
 id INTEGER PRIMARY KEY AUTOINCREMENT,
 owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
 vendor TEXT NOT NULL, sold_for INTEGER NOT NULL CHECK(sold_for>=0), original_instance INTEGER NOT NULL,
 was_full INTEGER NOT NULL CHECK(was_full IN(0,1)), original_tab INTEGER NOT NULL, original_slot INTEGER NOT NULL,
 item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL,
 grade TEXT, durability REAL, enhance_level INTEGER NOT NULL, amount INTEGER NOT NULL CHECK(amount>0),
 option_choice TEXT, expire_time TEXT, created_at TEXT, misses INTEGER NOT NULL DEFAULT 0,
 is_bound INTEGER NOT NULL DEFAULT 0 CHECK(is_bound IN(0,1))
);
CREATE TABLE IF NOT EXISTS track2_merchant_status (
 sale INTEGER NOT NULL REFERENCES track2_merchant_sale(id) ON DELETE CASCADE, kind TEXT NOT NULL,
 status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(sale,kind,status_key)
);
CREATE TABLE IF NOT EXISTS track2_merchant_pity (
 sale INTEGER PRIMARY KEY REFERENCES track2_merchant_sale(id) ON DELETE CASCADE,
 level INTEGER NOT NULL CHECK(level BETWEEN 0 AND 20),
 misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 100)
);
CREATE TABLE IF NOT EXISTS track2_merchant_dye (
 sale INTEGER NOT NULL REFERENCES track2_merchant_sale(id) ON DELETE CASCADE,
 channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),
 color INTEGER NOT NULL, PRIMARY KEY(sale,channel)
);
CREATE TABLE IF NOT EXISTS track2_mail (
 id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
 milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,
 gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
 is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0,
 UNIQUE(owner,milestone)
);
