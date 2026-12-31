-- L124 v03 早期任务库夹具：character_quest 缺 on_notice/notice_order/quest_type，不含 CashOptionTable。
CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT (datetime('now')),
    last_login_at  TEXT
);

CREATE TABLE game_character (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    account_id    INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
    slot_index    INTEGER NOT NULL,
    name          TEXT    NOT NULL,
    class_id      INTEGER NOT NULL DEFAULT 0,
    level         INTEGER NOT NULL DEFAULT 1,
    exp           INTEGER NOT NULL DEFAULT 0,
    gold          INTEGER NOT NULL DEFAULT 0,
    dia           INTEGER NOT NULL DEFAULT 0,
    raw_blob      BLOB,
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
    gender        INTEGER NOT NULL DEFAULT 0,
    delete_at     TEXT,
    created_at    TEXT    NOT NULL DEFAULT (datetime('now')),
    updated_at    TEXT    NOT NULL DEFAULT (datetime('now')),
    UNIQUE(account_id, slot_index)
);

CREATE TABLE character_progress (
    character_id    INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,
    enter_count     INTEGER NOT NULL DEFAULT 0,
    first_enter_at  TEXT,
    tutorial_done   INTEGER NOT NULL DEFAULT 0,
    tutorial_stage  TEXT,
    current_village TEXT NOT NULL DEFAULT 'Ep01Village01',
    pending_guides  TEXT NOT NULL DEFAULT '',
    last_enter_at   TEXT
);

CREATE TABLE character_quest (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    quest_id TEXT NOT NULL,
    state TEXT NOT NULL,
    state_num INTEGER,
    progress TEXT NOT NULL DEFAULT '',
    accepted_at TEXT,
    completed_at TEXT,
    source TEXT,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (character_id, quest_id)
);

CREATE TABLE character_quest_history (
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

INSERT INTO account(id, login, password_hash, cash_point)
VALUES (1, 'l124_v03_user', 'hash_v03', 250);

INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)
VALUES (103, 1, 0, 'L124QuestHero', 2, 12, 3400);

INSERT INTO character_progress(character_id, enter_count, tutorial_done)
VALUES (103, 3, 1);

INSERT INTO character_quest(character_id, quest_id, state, state_num, progress, source)
VALUES (103, 'Ep01_Q001_Legacy', 'ACCEPTED', 2, '1/3', 'l124_v03_fixture');
