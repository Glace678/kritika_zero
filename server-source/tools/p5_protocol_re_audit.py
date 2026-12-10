#!/usr/bin/env python3
"""
Phase 5 (S03) Read-Only PE32 + MSVC RTTI + Capstone Wire Layout Auditor.

Strictly read-only static interoperability analysis of local client binaries:
  - /var/tmp/kritika_work/runtime/client_ref/JFZR.exe
  - /var/tmp/kritika_work/zero_ref/kritika_test/allmCommonDLL_NoOpt.dll

Extracts C++ RTTI TypeDescriptors, CompleteObjectLocators, VTables, MD5 opcode
initializers, Serialize/Deserialize virtual function VAs, and exact wire field
serialization sequences for 12 previously unimplemented C2S uplinks, 14 paired
S2C responses, and 5 shared structures. Never modifies any binary file.
"""

from __future__ import annotations

import argparse
import csv
import datetime
import hashlib
import json
import os
import struct
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

DEFAULT_PYDEPS = Path("/var/tmp/kritika_work/pydeps")
if DEFAULT_PYDEPS.is_dir() and str(DEFAULT_PYDEPS) not in sys.path:
    sys.path.insert(0, str(DEFAULT_PYDEPS))

import capstone  # type: ignore
import pefile  # type: ignore

WRITER_SLOT_MAP: Dict[int, str] = {
    0x18: "begin_struct",
    0x1C: "wstring",
    0x20: "string",
    0x24: "wcstr_len",
    0x28: "serializable_object",
    0x2C: "cstr",
    0x30: "wcstr",
    0x34: "vec2f",
    0x38: "vec4f",
    0x3C: "quat",
    0x40: "vec3f",
    0x44: "vec2f_alt",
    0x48: "f32",
    0x4C: "f64",
    0x50: "u64",
    0x54: "i64",
    0x58: "u32",
    0x5C: "i32",
    0x60: "u16",
    0x64: "i16",
    0x68: "u8",
    0x6C: "i8",
    0x70: "bool8",
}

PROTOCOL_SPECS: List[Dict[str, Any]] = [
    {
        "id": "P5-01",
        "domain": "PetSystem",
        "summary": "Persist automatic pet food item consumption setting per character",
        "uplink": (
            "Apple::Protocol::ToServer::InventorySystem::RequestSetAutoConsumePetFood",
            ".?AURequestSetAutoConsumePetFood@InventorySystem@ToServer@Protocol@Apple@@",
            0xC452,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::InventorySystem::RequestSetAutoConsumePetFood",
                ".?AURequestSetAutoConsumePetFood@InventorySystem@FromServer@Protocol@Apple@@",
                0xE215,
            )
        ],
    },
    {
        "id": "P5-02",
        "domain": "InventoryLockSystem",
        "summary": "Lock or unlock owned bag/equipped item instance and broadcast state delta",
        "uplink": (
            "Apple::Protocol::ToServer::InventorySystem::RequestItemLockState",
            ".?AURequestItemLockState@InventorySystem@ToServer@Protocol@Apple@@",
            0x3213,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::InventorySystem::RequestItemLockStateResult",
                ".?AURequestItemLockStateResult@InventorySystem@FromServer@Protocol@Apple@@",
                0xECA2,
            ),
            (
                "Apple::Protocol::FromServer::InventorySystem::ItemLockStateChangeList",
                ".?AUItemLockStateChangeList@InventorySystem@FromServer@Protocol@Apple@@",
                0xC652,
            ),
        ],
    },
    {
        "id": "P5-03",
        "domain": "AvatarWardrobeSystem",
        "summary": "Paginated query of saved avatar quick-change wardrobe presets",
        "uplink": (
            "Apple::Protocol::ToServer::InventorySystem::GetAvatarQuickSlotList",
            ".?AUGetAvatarQuickSlotList@InventorySystem@ToServer@Protocol@Apple@@",
            0x0F06,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::InventorySystem::GetAvatarQuickSlotList",
                ".?AUGetAvatarQuickSlotList@InventorySystem@FromServer@Protocol@Apple@@",
                0x0FBB,
            )
        ],
    },
    {
        "id": "P5-04",
        "domain": "AvatarWardrobeSystem",
        "summary": "Bind equipment parts to bag avatar items in a quick-slot preset",
        "uplink": (
            "Apple::Protocol::ToServer::InventorySystem::RegistAvatarQuickSlot",
            ".?AURegistAvatarQuickSlot@InventorySystem@ToServer@Protocol@Apple@@",
            0x2483,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::InventorySystem::RegistAvatarQuickSlot",
                ".?AURegistAvatarQuickSlot@InventorySystem@FromServer@Protocol@Apple@@",
                0x9031,
            )
        ],
    },
    {
        "id": "P5-05",
        "domain": "CollectionSystem",
        "summary": "Bookmark or unbookmark item/card collection entries",
        "uplink": (
            "Apple::Protocol::ToServer::CollectionSystem::MarkingItemCollection",
            ".?AUMarkingItemCollection@CollectionSystem@ToServer@Protocol@Apple@@",
            0x12A6,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::CollectionSystem::MarkingItemCollection",
                ".?AUMarkingItemCollection@CollectionSystem@FromServer@Protocol@Apple@@",
                0x16D2,
            )
        ],
    },
    {
        "id": "P5-06",
        "domain": "SocialBlockSystem",
        "summary": "Add target character to persistent social blocklist and return profile",
        "uplink": (
            "Apple::Protocol::ToServer::FriendSystem::RequestAddBlockingInfo",
            ".?AURequestAddBlockingInfo@FriendSystem@ToServer@Protocol@Apple@@",
            0xF391,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::FriendSystem::RequestAddBlockingInfo",
                ".?AURequestAddBlockingInfo@FriendSystem@FromServer@Protocol@Apple@@",
                0x784B,
            )
        ],
    },
    {
        "id": "P5-07",
        "domain": "SocialBlockSystem",
        "summary": "Remove target character from persistent social blocklist",
        "uplink": (
            "Apple::Protocol::ToServer::FriendSystem::RequestDeleteBlockingInfo",
            ".?AURequestDeleteBlockingInfo@FriendSystem@ToServer@Protocol@Apple@@",
            0x2A79,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::FriendSystem::RequestDeleteBlockingInfo",
                ".?AURequestDeleteBlockingInfo@FriendSystem@FromServer@Protocol@Apple@@",
                0x5379,
            )
        ],
    },
    {
        "id": "P5-08",
        "domain": "SocialMemoSystem",
        "summary": "Update persistent social friend/block note for target character",
        "uplink": (
            "Apple::Protocol::ToServer::FriendSystem::RequestChangeMemo",
            ".?AURequestChangeMemo@FriendSystem@ToServer@Protocol@Apple@@",
            0xE95A,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::FriendSystem::RequestChangeMemo",
                ".?AURequestChangeMemo@FriendSystem@FromServer@Protocol@Apple@@",
                0x798A,
            )
        ],
    },
    {
        "id": "P5-09",
        "domain": "BankGoldSystem",
        "summary": "Transactional gold deposit from character wallet into storage bank",
        "uplink": (
            "Apple::Protocol::ToServer::BankSystem::PutGoldIntoBank",
            ".?AUPutGoldIntoBank@BankSystem@ToServer@Protocol@Apple@@",
            0xA1F5,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::BankSystem::PutGoldIntoBank",
                ".?AUPutGoldIntoBank@BankSystem@FromServer@Protocol@Apple@@",
                0x36F4,
            ),
            (
                "Apple::Protocol::FromServer::BankSystem::SetBankGold",
                ".?AUSetBankGold@BankSystem@FromServer@Protocol@Apple@@",
                0x9566,
            ),
        ],
    },
    {
        "id": "P5-10",
        "domain": "BankGoldSystem",
        "summary": "Transactional gold withdrawal from storage bank into character wallet",
        "uplink": (
            "Apple::Protocol::ToServer::BankSystem::TakeGoldOutOfBank",
            ".?AUTakeGoldOutOfBank@BankSystem@ToServer@Protocol@Apple@@",
            0xBD4D,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::BankSystem::TakeGoldOutOfBank",
                ".?AUTakeGoldOutOfBank@BankSystem@FromServer@Protocol@Apple@@",
                0x6724,
            )
        ],
    },
    {
        "id": "P5-11",
        "domain": "WorldBossRankSystem",
        "summary": "Query active World Boss season HP, weaknesses, damage, and schedule",
        "uplink": (
            "Apple::Protocol::ToServer::RankSystem::GetWorldBossInfo",
            ".?AUGetWorldBossInfo@RankSystem@ToServer@Protocol@Apple@@",
            0xC356,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::RankSystem::GetWorldBossInfo",
                ".?AUGetWorldBossInfo@RankSystem@FromServer@Protocol@Apple@@",
                0xD479,
            )
        ],
    },
    {
        "id": "P5-12",
        "domain": "StageInteractiveNpcSystem",
        "summary": "Trigger and persist interactive dungeon/village NPC mechanism activation",
        "uplink": (
            "Apple::Protocol::ToServer::ActorSystem::PressInteractiveNpc",
            ".?AUPressInteractiveNpc@ActorSystem@ToServer@Protocol@Apple@@",
            0x29DD,
        ),
        "downlinks": [
            (
                "Apple::Protocol::FromServer::ActorSystem::PressInteractiveNpc",
                ".?AUPressInteractiveNpc@ActorSystem@FromServer@Protocol@Apple@@",
                0x64E7,
            )
        ],
    },
]

SHARED_STRUCT_SPECS: List[Tuple[str, str]] = [
    ("Apple::DateTime", ".?AVDateTime@Apple@@"),
    ("Apple::ChangItemLockInfo", ".?AUChangItemLockInfo@Apple@@"),
    ("Apple::ChangeItemLockState", ".?AUChangeItemLockState@Apple@@"),
    ("Apple::BlockingInfo", ".?AUBlockingInfo@Apple@@"),
    ("Apple::WorldBossPlayerData", ".?AUWorldBossPlayerData@Apple@@"),
]


def hash16(text: str) -> int:
    acc = 0
    for ch in text:
        acc = (acc * 31 + (ord(ch) % 31)) % 64_000_000
    return acc & 0xFFFF


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


class PeReadOnlyImage:
    def __init__(self, path: Path) -> None:
        self.path = path
        self.raw = path.read_bytes()
        self.pe = pefile.PE(data=self.raw, fast_load=True)
        self.base = self.pe.OPTIONAL_HEADER.ImageBase
        self.cs = capstone.Cs(capstone.CS_ARCH_X86, capstone.CS_MODE_32)
        self.cs.detail = True
        self.sections: Dict[str, Tuple[int, int, int]] = {}
        for sec in self.pe.sections:
            name = sec.Name.rstrip(b"\x00").decode("ascii", errors="ignore")
            va_start = self.base + sec.VirtualAddress
            va_end = va_start + sec.Misc_VirtualSize
            self.sections[name] = (va_start, va_end, sec.PointerToRawData)

    def va_to_offset(self, va: int) -> Optional[int]:
        rva = va - self.base
        if rva < 0:
            return None
        try:
            off = self.pe.get_offset_from_rva(rva)
            if 0 <= off < len(self.raw):
                return off
        except Exception:
            return None
        return None

    def offset_to_va(self, offset: int) -> int:
        return self.base + self.pe.get_rva_from_offset(offset)

    def u32(self, va: int) -> Optional[int]:
        off = self.va_to_offset(va)
        if off is None or off + 4 > len(self.raw):
            return None
        return struct.unpack_from("<I", self.raw, off)[0]

    def read_ascii_z(self, va: int, max_len: int = 256) -> Optional[str]:
        off = self.va_to_offset(va)
        if off is None:
            return None
        end = self.raw.find(b"\x00", off, min(len(self.raw), off + max_len))
        if end == -1:
            return None
        try:
            return self.raw[off:end].decode("ascii")
        except UnicodeDecodeError:
            return None

    def read_utf16_z(self, va: int, max_chars: int = 96) -> Optional[str]:
        off = self.va_to_offset(va)
        if off is None:
            return None
        chars: List[int] = []
        for idx in range(max_chars):
            pos = off + idx * 2
            if pos + 2 > len(self.raw):
                return None
            unit = struct.unpack_from("<H", self.raw, pos)[0]
            if unit == 0:
                try:
                    return "".join(chr(c) for c in chars)
                except ValueError:
                    return None
            if unit < 0x20 or unit > 0x7E:
                return None
            chars.append(unit)
        return None

    def find_rtti_vtable(self, mangled_name: str) -> Tuple[int, int, int]:
        needle = mangled_name.encode("ascii") + b"\x00"
        str_off = self.raw.find(needle)
        if str_off < 0:
            raise RuntimeError(f"RTTI TypeDescriptor not found: {mangled_name}")
        td_va = self.offset_to_va(str_off - 8)

        col_pattern = struct.pack("<IIII", 0, 0, 0, td_va)
        search_pos = 0
        while True:
            col_off = self.raw.find(col_pattern, search_pos)
            if col_off < 0:
                raise RuntimeError(f"CompleteObjectLocator not found for {mangled_name}")
            col_va = self.offset_to_va(col_off)
            col_ptr_bytes = struct.pack("<I", col_va)
            vt_ref = self.raw.find(col_ptr_bytes)
            if vt_ref >= 0:
                vtable_va = self.offset_to_va(vt_ref + 4)
                first_fn = self.u32(vtable_va)
                text_lo, text_hi, _ = self.sections[".text"]
                if first_fn is not None and text_lo <= first_fn < text_hi:
                    return td_va, col_va, vtable_va
            search_pos = col_off + 4

    def rtti_name_from_vtable(self, vtable_va: int) -> Optional[str]:
        col_va = self.u32(vtable_va - 4)
        if col_va is None:
            return None
        td_va = self.u32(col_va + 12)
        if td_va is None:
            return None
        return self.read_ascii_z(td_va + 8, 240)


class ClientPeAuditor:
    def __init__(self, exe_path: Path, dll_path: Path, catalog_path: Optional[Path]) -> None:
        self.exe = PeReadOnlyImage(exe_path)
        self.dll = PeReadOnlyImage(dll_path)
        self.catalog = self._load_catalog(catalog_path)

    @staticmethod
    def _load_catalog(path: Optional[Path]) -> Dict[str, int]:
        if path is None or not path.is_file():
            return {}
        mapping: Dict[str, int] = {}
        with path.open("r", encoding="utf-8") as fh:
            reader = csv.DictReader(fh)
            for row in reader:
                cls_name = (row.get("name") or row.get("class_name") or "").strip()
                op_raw = (row.get("opcode") or row.get("opcode_dec") or "").strip()
                if cls_name and op_raw:
                    try:
                        mapping[cls_name] = int(op_raw, 0)
                    except ValueError:
                        pass
        return mapping

    def audit_serializer_dll(self) -> Dict[str, Any]:
        result: Dict[str, Any] = {}
        for label, mangled in [
            ("AllM::Serializer::BinaryStreamWriter", ".?AVBinaryStreamWriter@Serializer@AllM@@"),
            ("AllM::Serializer::BinaryStreamReader", ".?AVBinaryStreamReader@Serializer@AllM@@"),
        ]:
            td_va, col_va, vt_va = self.dll.find_rtti_vtable(mangled)
            slots = []
            for idx in range(30):
                fn_va = self.dll.u32(vt_va + idx * 4) or 0
                ret_bytes = ""
                fn_off = self.dll.va_to_offset(fn_va)
                if fn_off is not None:
                    for ins in self.dll.cs.disasm(self.dll.raw[fn_off : fn_off + 96], fn_va):
                        if ins.mnemonic == "ret":
                            ret_bytes = ins.op_str.strip()
                            break
                mapped = WRITER_SLOT_MAP.get(idx * 4, "") if "Writer" in label else ""
                slots.append(
                    {
                        "slot_index": idx,
                        "vtable_offset": f"+0x{idx * 4:02X}",
                        "function_va": f"0x{fn_va:08X}",
                        "ret_bytes": ret_bytes,
                        "mapped_wire_type": mapped,
                    }
                )
            result[label] = {
                "type_descriptor_va": f"0x{td_va:08X}",
                "complete_object_locator_va": f"0x{col_va:08X}",
                "vtable_va": f"0x{vt_va:08X}",
                "slots": slots,
            }
        return result

    def extract_wire_identity(self, native_class: str, vtable_va: int) -> Dict[str, Any]:
        name_fn = self.exe.u32(vtable_va + 0x0C) or 0
        opcode_fn = self.exe.u32(vtable_va + 0x10) or 0
        fn_off = self.exe.va_to_offset(opcode_fn)
        if fn_off is None:
            raise RuntimeError(f"Invalid opcode accessor VA 0x{opcode_fn:08X}")

        opcode_bss_va: Optional[int] = None
        for ins in self.exe.cs.disasm(self.exe.raw[fn_off : fn_off + 32], opcode_fn):
            if ins.mnemonic in ("mov", "movzx") and "word ptr [" in ins.op_str:
                start = ins.op_str.find("[") + 1
                end = ins.op_str.find("]", start)
                opcode_bss_va = int(ins.op_str[start:end], 16)
                break
        if opcode_bss_va is None:
            raise RuntimeError(f"Unable to locate opcode BSS address for {native_class}")

        # Pattern in dynamic initializer: 66 A3 <opcode_bss_va_le32>  (mov word ptr [bss], ax)
        pat = b"\x66\xa3" + struct.pack("<I", opcode_bss_va)
        hit_off = self.exe.raw.find(pat)
        if hit_off < 0:
            raise RuntimeError(f"Opcode dynamic initializer not found for {native_class}")

        # MSVC dynamic initializers are 16-byte aligned and preceded by 0xCC/0xC3
        hit_va = self.exe.offset_to_va(hit_off)
        opcode_init_va = hit_va & ~0xF
        while opcode_init_va > hit_va - 0x60:
            cand_off = self.exe.va_to_offset(opcode_init_va)
            if cand_off is not None and cand_off > 0 and self.exe.raw[cand_off - 2 : cand_off] == b"\xcc\xcc":
                break
            opcode_init_va -= 0x10
        init_off = self.exe.va_to_offset(opcode_init_va) or hit_off

        digest_bss_va: Optional[int] = None
        for ins in self.exe.cs.disasm(self.exe.raw[init_off : hit_off + 10], opcode_init_va):
            if ins.mnemonic == "mov" and ins.op_str.startswith("eax, dword ptr ["):
                s = ins.op_str.find("[") + 1
                e = ins.op_str.find("]", s)
                digest_bss_va = int(ins.op_str[s:e], 16)
                break
        if digest_bss_va is None:
            raise RuntimeError(f"Digest BSS global not found for {native_class}")

        digest_store_pat = b"\xa3" + struct.pack("<I", digest_bss_va)
        digest_hit = self.exe.raw.find(digest_store_pat, max(0, init_off - 0x80), init_off + 0x80)
        if digest_hit < 0:
            digest_hit = self.exe.raw.find(digest_store_pat)
        if digest_hit < 0:
            raise RuntimeError(f"Digest initializer not found for {native_class}")

        d_hit_va = self.exe.offset_to_va(digest_hit)
        digest_init_va = d_hit_va & ~0xF
        while digest_init_va > d_hit_va - 0x60:
            cand_off = self.exe.va_to_offset(digest_init_va)
            if cand_off is not None and cand_off > 0 and self.exe.raw[cand_off - 2 : cand_off] == b"\xcc\xcc":
                break
            digest_init_va -= 0x10
        d_off = self.exe.va_to_offset(digest_init_va) or digest_hit

        md5_lit_va = 0
        for ins in self.exe.cs.disasm(self.exe.raw[d_off : digest_hit + 8], digest_init_va):
            if ins.mnemonic == "push" and ins.op_str.startswith("0x"):
                md5_lit_va = int(ins.op_str, 16)
                break
        md5_str = self.exe.read_utf16_z(md5_lit_va, 40) or ""
        if len(md5_str) != 32:
            raise RuntimeError(f"Unexpected MD5 string '{md5_str}' at 0x{md5_lit_va:08X}")

        opcode_dec = hash16(md5_str)
        short_key = native_class.replace("Apple::Protocol::", "")
        cat_verified: Optional[bool] = None
        if self.catalog:
            cat_val = self.catalog.get(native_class) or self.catalog.get(short_key)
            cat_verified = (cat_val == opcode_dec) if cat_val is not None else False

        return {
            "opcode_hex": f"0x{opcode_dec:04X}",
            "opcode_dec": opcode_dec,
            "md5_digest": md5_str,
            "md5_literal_va": f"0x{md5_lit_va:08X}",
            "digest_initializer_va": f"0x{digest_init_va:08X}",
            "opcode_initializer_va": f"0x{opcode_init_va:08X}",
            "name_accessor_va": f"0x{name_fn:08X}",
            "opcode_accessor_va": f"0x{opcode_fn:08X}",
            "catalog_verified": cat_verified,
        }

    def disassemble_fields(self, writer_va: int) -> List[Dict[str, Any]]:
        fn_off = self.exe.va_to_offset(writer_va)
        if fn_off is None:
            return []
        rdata_lo, rdata_hi, _ = self.exe.sections[".rdata"]

        pushed_imms: List[int] = []
        wrapper_vt: Optional[int] = None
        last_obj_disp = ""
        fields: List[Dict[str, Any]] = []

        for ins in self.exe.cs.disasm(self.exe.raw[fn_off : fn_off + 512], writer_va):
            if ins.mnemonic == "mov" and "dword ptr [" in ins.op_str and ", 0x" in ins.op_str:
                rhs = ins.op_str.split(",")[-1].strip()
                try:
                    cand = int(rhs, 16)
                    if rdata_lo <= cand < rdata_hi:
                        wrapper_vt = cand
                except ValueError:
                    pass
            elif ins.mnemonic == "lea" and "[esi + 0x" in ins.op_str:
                s = ins.op_str.find("+ 0x") + 2
                e = ins.op_str.find("]", s)
                last_obj_disp = f"+0x{int(ins.op_str[s:e], 16):02X}"
            elif ins.mnemonic == "push" and ins.op_str.startswith("0x"):
                try:
                    pushed_imms.append(int(ins.op_str, 16))
                except ValueError:
                    pass
            elif ins.mnemonic == "call":
                field_name: Optional[str] = None
                for imm in reversed(pushed_imms[-4:]):
                    if rdata_lo <= imm < rdata_hi:
                        s = self.exe.read_utf16_z(imm, 64)
                        if s and "::" not in s and len(s) <= 48:
                            field_name = s
                            break
                if ins.op_str.startswith("dword ptr [") and "+ 0x" in ins.op_str:
                    s = ins.op_str.find("+ 0x") + 2
                    e = ins.op_str.find("]", s)
                    slot_disp = int(ins.op_str[s:e], 16)
                    if slot_disp == 0x18:
                        pushed_imms.clear()
                        wrapper_vt = None
                        continue
                    if field_name:
                        wtype = WRITER_SLOT_MAP.get(slot_disp, f"slot_0x{slot_disp:02X}")
                        dispatch = f"vtable+0x{slot_disp:02X}"
                        entry: Dict[str, Any] = {
                            "ordinal": len(fields),
                            "name": field_name,
                            "wire_type": wtype,
                            "call_site_va": f"0x{ins.address:08X}",
                            "dispatch": dispatch,
                            "object_offset": last_obj_disp,
                        }
                        if slot_disp == 0x28 and wrapper_vt is not None:
                            rtti = self.exe.rtti_name_from_vtable(wrapper_vt) or ""
                            entry["dispatch"] = f"vtable+0x28 (wrapper=0x{wrapper_vt:08X})"
                            entry["field_tag_u16"] = hash16(field_name)
                            if "DateTime@Apple" in rtti:
                                entry["wire_type"] = "date_time"
                                entry["type_tag_u16"] = hash16("Apple::DateTime")
                            elif "ChangItemLockInfo@Apple" in rtti:
                                entry["wire_type"] = "object<Apple::ChangItemLockInfo>"
                                entry["type_tag_u16"] = hash16("Apple::ChangItemLockInfo")
                            elif "BlockingInfo@Apple" in rtti:
                                entry["wire_type"] = "object<Apple::BlockingInfo>"
                                entry["type_tag_u16"] = hash16("Apple::BlockingInfo")
                            elif "WorldBossPlayerData@Apple" in rtti:
                                entry["wire_type"] = "object<Apple::WorldBossPlayerData>"
                                entry["type_tag_u16"] = hash16("Apple::WorldBossPlayerData")
                        fields.append(entry)
                elif ins.op_str.startswith("0x") and field_name:
                    helper_va = int(ins.op_str, 16)
                    helper_rtti = self._inspect_container_helper(helper_va)
                    wtype = "container"
                    if "KeyedContainerSerialize" in helper_rtti:
                        wtype = f"map(typeTag={hash16('associative_array')}):{helper_rtti}"
                    elif "ContainerSerialize" in helper_rtti:
                        wtype = f"vector(typeTag={hash16('array')}):{helper_rtti}"
                    fields.append(
                        {
                            "ordinal": len(fields),
                            "name": field_name,
                            "wire_type": wtype,
                            "field_tag_u16": hash16(field_name),
                            "call_site_va": f"0x{ins.address:08X}",
                            "dispatch": f"helper@0x{helper_va:08X}",
                            "object_offset": last_obj_disp,
                        }
                    )
                pushed_imms.clear()
                wrapper_vt = None
                last_obj_disp = ""
            elif ins.mnemonic in ("ret", "jmp") and ins.address > writer_va + 8:
                if ins.mnemonic == "ret":
                    break
        return fields

    def _inspect_container_helper(self, helper_va: int) -> str:
        off = self.exe.va_to_offset(helper_va)
        if off is None:
            return ""
        rdata_lo, rdata_hi, _ = self.exe.sections[".rdata"]
        for ins in self.exe.cs.disasm(self.exe.raw[off : off + 160], helper_va):
            if ins.mnemonic == "mov" and ", 0x" in ins.op_str:
                try:
                    cand = int(ins.op_str.split(",")[-1].strip(), 16)
                    if rdata_lo <= cand < rdata_hi:
                        name = self.exe.rtti_name_from_vtable(cand)
                        if name and "Serialize" in name:
                            return name
                except ValueError:
                    pass
            if ins.mnemonic == "ret":
                break
        return ""

    def audit_class(self, native_class: str, mangled: str, is_protocol: bool) -> Dict[str, Any]:
        td_va, col_va, vt_va = self.exe.find_rtti_vtable(mangled)
        writer_va = self.exe.u32(vt_va) or 0
        reader_va = self.exe.u32(vt_va + 4) or 0
        record: Dict[str, Any] = {
            "native_class": native_class,
            "rtti_mangled": mangled,
            "type_descriptor_va": f"0x{td_va:08X}",
            "complete_object_locator_va": f"0x{col_va:08X}",
            "vtable_va": f"0x{vt_va:08X}",
            "serialize_writer_va": f"0x{writer_va:08X}",
            "deserialize_reader_va": f"0x{reader_va:08X}",
            "type_tag_u16": hash16(native_class),
            "fields": self.disassemble_fields(writer_va),
        }
        if is_protocol:
            record["wire_identity"] = self.extract_wire_identity(native_class, vt_va)
        return record

    def run_full_audit(self) -> Dict[str, Any]:
        text_lo, text_hi, _ = self.exe.sections[".text"]
        serializer_info = self.audit_serializer_dll()

        pairs: List[Dict[str, Any]] = []
        for spec in PROTOCOL_SPECS:
            up_cls, up_mangled, expected_up_op = spec["uplink"]
            up_data = self.audit_class(up_cls, up_mangled, is_protocol=True)
            actual_up_op = up_data["wire_identity"]["opcode_dec"]
            if actual_up_op != expected_up_op:
                raise AssertionError(
                    f"Opcode mismatch for {up_cls}: expected 0x{expected_up_op:04X}, got 0x{actual_up_op:04X}"
                )
            s2c_list = []
            for dn_cls, dn_mangled, expected_dn_op in spec["downlinks"]:
                dn_data = self.audit_class(dn_cls, dn_mangled, is_protocol=True)
                actual_dn_op = dn_data["wire_identity"]["opcode_dec"]
                if actual_dn_op != expected_dn_op:
                    raise AssertionError(
                        f"Opcode mismatch for {dn_cls}: expected 0x{expected_dn_op:04X}, got 0x{actual_dn_op:04X}"
                    )
                s2c_list.append(dn_data)
            pairs.append(
                {
                    "id": spec["id"],
                    "domain": spec["domain"],
                    "summary": spec["summary"],
                    "c2s": up_data,
                    "s2c": s2c_list,
                }
            )

        shared = [
            self.audit_class(cls_name, mangled, is_protocol=False)
            for cls_name, mangled in SHARED_STRUCT_SPECS
        ]

        return {
            "audit_date": datetime.date.today().isoformat(),
            "mode": "read-only-static-pe32-rtti-interoperability-audit",
            "client_binary": {
                "path": str(self.exe.path),
                "sha256": sha256_file(self.exe.path),
                "image_base": f"0x{self.exe.base:08X}",
                "text_range": [f"0x{text_lo:08X}", f"0x{text_hi:08X}"],
            },
            "common_dll_reference": {
                "path": str(self.dll.path),
                "sha256": sha256_file(self.dll.path),
                "image_base": f"0x{self.dll.base:08X}",
                "serializer_vtables": serializer_info,
            },
            "c2s_protocol_count": len(pairs),
            "protocol_pairs": pairs,
            "shared_structures": shared,
        }


def _resolve_default_binary(env_var: str, filename: str, fallbacks: List[Path]) -> Path:
    env_val = os.environ.get(env_var)
    if env_val and Path(env_val).is_file():
        return Path(env_val)
    repo_root = Path(__file__).resolve().parents[2]
    candidates = [
        repo_root.parent / filename,
        repo_root / ".." / "kritika_test" / filename,
        Path(r"E:\疾风之刃\kritika_test") / filename,
        *fallbacks,
    ]
    for cand in candidates:
        if cand.is_file():
            return cand.resolve()
    return fallbacks[-1]


def main() -> int:
    parser = argparse.ArgumentParser(description="Read-only PE32 + RTTI protocol layout auditor for kritika_zero")
    parser.add_argument(
        "--client-exe",
        type=Path,
        default=_resolve_default_binary(
            "JFZR_CLIENT_EXE",
            "JFZR.exe",
            [Path("/var/tmp/kritika_work/runtime/client_ref/JFZR.exe")],
        ),
    )
    parser.add_argument(
        "--common-dll",
        type=Path,
        default=_resolve_default_binary(
            "JFZR_COMMON_DLL",
            "allmCommonDLL_NoOpt.dll",
            [Path("/var/tmp/kritika_work/zero_ref/kritika_test/allmCommonDLL_NoOpt.dll")],
        ),
    )
    parser.add_argument(
        "--catalog",
        type=Path,
        default=Path(__file__).resolve().parents[1] / "src/main/resources/opcodes.csv",
    )
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--self-check", action="store_true", help="Run live PE32/RTTI self-verification")
    args = parser.parse_args()

    auditor = ClientPeAuditor(args.client_exe, args.common_dll, args.catalog)
    report = auditor.run_full_audit()

    if args.self_check:
        assert report["c2s_protocol_count"] == 12
        total_s2c = sum(len(item["s2c"]) for item in report["protocol_pairs"])
        assert total_s2c == 14
        assert len(report["shared_structures"]) == 5
        print(
            f"SELF_CHECK_OK: verified {report['c2s_protocol_count']} C2S uplinks, "
            f"{total_s2c} S2C responses, and {len(report['shared_structures'])} shared structures "
            f"from {args.client_exe.name} & {args.common_dll.name}"
        )

    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    elif not args.self_check:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
