"""Read-only x86 PE string cross references for local compatibility diagnosis."""

import argparse
import struct
from pathlib import Path
import pefile
from capstone import Cs, CS_ARCH_X86, CS_MODE_32

p = argparse.ArgumentParser()
p.add_argument("exe")
p.add_argument("terms", nargs="+")
a = p.parse_args()
path = Path(a.exe)
raw = path.read_bytes()
pe = pefile.PE(data=raw)
base = pe.OPTIONAL_HEADER.ImageBase
md = Cs(CS_ARCH_X86, CS_MODE_32)
sections = [s for s in pe.sections if s.Characteristics & 0x20000000]
for term in a.terms:
    for encoding in ["ascii", "utf-16le"]:
        needle = term.encode(encoding)
        at = raw.find(needle)
        while at >= 0:
            addr = base + pe.get_rva_from_offset(at)
            print(f"\nSTRING {term!r} {encoding} VA={addr:08X}")
            for section in sections:
                data = section.get_data()
                start = 0
                while (xref := data.find(struct.pack("<I", addr), start)) >= 0:
                    start = xref + 4
                    va = base + section.VirtualAddress + xref
                    print(f"  XREF {va:08X}")
                    left = max(0, xref - 64)
                    # A nearby INT3 padding boundary usually starts a function.
                    boundary = data.rfind(b"\xcc", max(0, xref - 128), xref)
                    if boundary >= 0:
                        left = boundary + 1
                    for ins in md.disasm(data[left : xref + 84], base + section.VirtualAddress + left):
                        print(f"    {ins.address:08X} {ins.mnemonic:9s} {ins.op_str}")
            at = raw.find(needle, at + len(needle))
