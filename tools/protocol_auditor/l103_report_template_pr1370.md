# L103 Wire Contract Audit Report (Signedness, UTF-16LE `wstring`, LE ByteOrder)

## Executive Summary

- **Scanned Java Files**: {{SCANNED_FILES}}
- **Total Findings**: {{TOTAL_FINDINGS}}
  - `P1_SIGNEDNESS_MISMATCH`: {{SIGNEDNESS_COUNT}}
  - `P1_WSTRING_CONTRACT_DRIFT`: {{WSTRING_COUNT}}
  - `P1_ENDIANNESS_MISMATCH`: {{ENDIANNESS_COUNT}}
- **Schema Blast Radius (`p12_wire_schemas.tsv`)**: {{AFFECTED_ROUTES}} routes / {{AFFECTED_FIELDS}} signed integer fields (`i8`/`i16`/`i32`)
- **`P12WireDecoders.tryReadWideString*` Call Sites**: {{WSTRING_CALL_SITES}}

## Findings Overview

{{FINDINGS_TABLE}}

## Detailed Findings & Minimal Reproduction Payloads

{{FINDINGS_DETAILS}}

## Guardrails Applied

- Excludes write/encode switch arms (`writer.u8`/`u16`/`u32`) and properly sign-extended reads (`(byte)`, `(short)`, `(int)`, e.g. `NativeScalarCodec.java:L163-167`).
- Excludes non-wire file/XML BOM UTF-16LE readers and strict NUL-validated decoders (`P12ValueFields.readWideString`, `NativeScalarCodec.string`).
- Excludes `ByteBuffer.wrap`/`allocate` used solely for charset decoding (`StandardCharsets.UTF_16LE.newDecoder().decode(...)`), digest/hash updates (`MessageDigest.update(...)`), or BOM encoding probes.
