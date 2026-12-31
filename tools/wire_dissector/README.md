# Kritika SBox Wireshark Dissector (`kritika_sbox.lua`)

## Features
- **Dynamic `opcodes.csv` loading**: Auto-discovers `server-source/src/main/resources/opcodes.csv` (or `src/main/resources/opcodes.csv`, or an explicit Wireshark preference override) once on startup / prefs change, building an O(1) direction-bucketed catalog `catalog[direction][opcode_u16] = { name1, name2, ... }`.
- **100% Catalog & Collision Coverage**: Preserves all 1,614 entries (911 `S2C` + 703 `C2S`), uniquely disambiguates all 8 cross-direction collisions (e.g. `0x021F`), preserves all candidate aliases with `collision=true` for all 10 same-direction collisions (e.g. `C2S:0x06D8`, `S2C:0x3DD6`), and injects builtin `Heartbeat` (`0x0237`).
- **Direction Detection**: Automatically classifies `C2S`/`S2C` via configured server TCP ports (`23331,23332,23333`) with conversation-level fallback to `WhoAreYou` (`0x945D`, `S2C`) on custom ports.
- **Full Stream Container Rendering** (aligned with `FrameCodec.java` & `RawLzmaCodec.java`):
  - `0x55E0` (`NetStream`): 6-byte LE header + plaintext payload.
  - `0x73DE` (`CompressedNetStream`): heartbeat `0x0237`, `FrameCodec.unwrapContainer` (`0xE0 0x55` embedded sub-frame extraction), and 5-byte LZMA properties header annotation (`lc, lp, pb, dictSize`).
  - `0xFCAA` (`AdditionalHeaderNetStream`): extended header container annotation + full plaintext payload from offset `>= 6`.

## Usage in Wireshark / tshark
```bash
tshark -X lua_script:tools/wire_dissector/kritika_sbox.lua -r capture.pcapng
```
Or copy/symlink `tools/wire_dissector/kritika_sbox.lua` into Wireshark's personal plugins directory and configure `Edit -> Preferences -> Protocols -> KRITIKA` if `opcodes.csv` is stored elsewhere.

## Display Filter Fields
`kritika.length`, `kritika.stream_hash`, `kritika.stream_type`, `kritika.direction`, `kritika.opcode`, `kritika.opcode_name`, `kritika.opcode_aliases`, `kritika.opcode_collision`, `kritika.is_heartbeat`, `kritika.is_lzma`, `kritika.lzma_props`, `kritika.inner_opcode`, `kritika.inner_opcode_name`, `kritika.payload`.

## Running the Self-Test
```bash
python3 tools/wire_dissector/test_kritika_sbox.py
```
