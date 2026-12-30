# Kritika S-box Native Wireshark Lua Dissector

Zero-intrusion native Wireshark Lua dissector (`kritika_sbox.lua`) for real-time bidirectional S-box decryption, TCP stream desegmentation, and plaintext inspection of Kritika Gateway (`23332`), Game (`23331`), and WorldStatus (`23333`) traffic.

## Key Properties

- **Bidirectional `sbox_decode.bin`**: `sbox_encode.bin` is non-involutive (only 1,024 / 65,536 self-inverse entries). Both C2S uplink and S2C downlink encrypted streams are decrypted exclusively with `sbox_decode.bin` starting at frame offset `>= 4` (`totalLen` and `streamHash` stay plaintext).
- **Per-Session State Machine**: Tracks independent C2S and S2C 32-bit unsigned counters per `tcp.stream` (or canonical 4-tuple fallback). Automatically parses the 30-byte plaintext S2C `WhoAreYou` (`0x945D`) handshake to extract `EncKey` (frame bytes `10..13`, C2S) and `DecKey` (frame bytes `14..17`, S2C), falling back to `0xF8F2F2F8` or user-configured override keys.
- **TCP Reassembly & First-Pass Caching**: Handles coalesced multi-frame TCP segments (`while offset < tvb_len`), partial headers/bodies via `pinfo.desegment_offset` / `pinfo.desegment_len`, malformed frames (`totalLen < 6`), and caches decrypted output on first pass (`not pinfo.visited`) so random GUI frame clicks never drift cipher counters.
- **Dedicated Plaintext Hex View**: Adds a `Kritika Decrypted` secondary TVB tab in Wireshark's Packet Bytes pane alongside protocol tree fields and `0x73DE` container diagnostics (heartbeat `0x0237`, inner `0x55E0` unwrap, LZMA `0x5D` header marker).

## Usage

### Wireshark GUI

1. Copy `tools/wire_dissector/kritika_sbox.lua` to your Wireshark Personal Lua Plugins directory, or launch Wireshark with:
   ```bash
   wireshark -X lua_script:tools/wire_dissector/kritika_sbox.lua
   ```
2. If you copied the script outside the repository, set `Edit -> Preferences -> Protocols -> KRITIKA_SBOX -> sbox_decode.bin Path` to `server-source/src/main/resources/sbox_decode.bin`. When loaded in-place from `tools/wire_dissector/`, the path is auto-detected.

### tshark CLI

```bash
tshark -X lua_script:tools/wire_dissector/kritika_sbox.lua -2 -r capture.pcap \
  -Y kritika_sbox \
  -T fields -e frame.number -e tcp.stream -e kritika_sbox.direction \
  -e kritika_sbox.opcode -e kritika_sbox.counter_before -e kritika_sbox.decrypted_frame
```

### Preferences (`KRITIKA_SBOX`)

| Preference | Default | Description |
| --- | --- | --- |
| `gateway_port` | `23332` | Gateway server TCP port |
| `game_port` | `23331` | Game server TCP port |
| `worldstatus_port` | `23333` | Plaintext WorldStatus TCP port |
| `sbox_decode_path` | *(auto)* | Optional explicit path to 65,536-byte `sbox_decode.bin` |
| `force_key_override` | `false` | Ignore `WhoAreYou` keys and force configured override keys |
| `override_c2s_key` | `0xF8F2F2F8` | Override C2S uplink u32 key (hex or decimal) |
| `override_s2c_key` | `0xF8F2F2F8` | Override S2C downlink u32 key (hex or decimal) |

## Standalone Verification & Benchmark

```bash
lua5.3 tools/wire_dissector/verify_sbox.lua
luajit tools/wire_dissector/verify_sbox.lua
```
