package org.jfzr.protocol.p5;

import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.PacketReader;

import java.nio.charset.StandardCharsets;

/**
 * Defensive parser bounds and integrity guard for Phase 5 C2S packets.
 * Prevents oversized heap allocations, truncated reads, malformed UTF-16LE,
 * unaligned surrogates, embedded NUL/control injections, and invalid CRC-16 trailers.
 */
public final class P5DecodeGuard {

    public static final int MAX_P5_PAYLOAD_BYTES = 2048;
    public static final int ENVELOPE_TRAILER_LEN = 3;
    public static final int MAX_ID_CHARS = 64;
    public static final int MAX_CHARACTER_NAME_CHARS = 32;
    public static final int MAX_MEMO_CHARS = 120;
    public static final int MAX_QUICK_SLOT_CAPACITY = 32;
    public static final int MAX_QUICK_SLOT_ITEMS = 32;
    public static final int MAX_PAGE_INDEX = 64;
    public static final int MAX_PAGE_SIZE = 64;
    public static final int MAX_BANK_CATEGORY = 3;
    public static final long MAX_GOLD_TRANSACTION = 2_000_000_000L;

    public enum RejectCode {
        NONE,
        NULL_PAYLOAD,
        UNSUPPORTED_OPCODE,
        PAYLOAD_TOO_SHORT,
        PAYLOAD_TOO_LARGE,
        TRUNCATED_FIELD,
        BAD_ENVELOPE_CHECKSUM,
        TRAILING_BYTES,
        WRONG_FIELD_TAG,
        WRONG_TYPE_TAG,
        NEGATIVE_OR_OVERSIZED_CONTAINER,
        MALFORMED_UTF16,
        OVERSIZED_STRING,
        EMBEDDED_NUL_OR_CONTROL,
        VALUE_OUT_OF_RANGE
    }

    public record ValidationResult(
            boolean valid,
            RejectCode code,
            String detail,
            P5Messages.C2SMessage decoded
    ) {
        public static ValidationResult ok(P5Messages.C2SMessage message) {
            return new ValidationResult(true, RejectCode.NONE, "OK", message);
        }

        public static ValidationResult fail(RejectCode code, String detail) {
            return new ValidationResult(false, code, detail, null);
        }
    }

    public static final class GuardException extends Exception {
        private final RejectCode rejectCode;

        public GuardException(RejectCode rejectCode, String message) {
            super(message);
            this.rejectCode = rejectCode;
        }

        public RejectCode rejectCode() {
            return rejectCode;
        }
    }

    private P5DecodeGuard() {
    }

    public static ValidationResult validate(int opcode, byte[] payload) {
        return validate(opcode, payload, false);
    }

    /**
     * Validates a live network C2S uplink, requiring the native 3-byte [seq, crc16] trailer
     * unless {@code -Djfzr.test.legacyUplinks=true} is explicitly enabled for fixture tests.
     */
    public static ValidationResult validateUplink(int opcode, byte[] payload) {
        return validate(opcode, payload, !Boolean.getBoolean("jfzr.test.legacyUplinks"));
    }

    private static ValidationResult validate(int opcode, byte[] payload, boolean requireTrailer) {
        if (payload == null) {
            return ValidationResult.fail(RejectCode.NULL_PAYLOAD, "Payload byte array is null");
        }
        int normalized = opcode & 0xFFFF;
        if (!P5Opcodes.isSupportedUplink(normalized)) {
            return ValidationResult.fail(
                    RejectCode.UNSUPPORTED_OPCODE,
                    "Unsupported P5 opcode: 0x" + Integer.toHexString(normalized)
            );
        }
        if (payload.length > MAX_P5_PAYLOAD_BYTES) {
            return ValidationResult.fail(
                    RejectCode.PAYLOAD_TOO_LARGE,
                    "Payload exceeds P5 defensive cap (" + payload.length + " > " + MAX_P5_PAYLOAD_BYTES + ")"
            );
        }
        try {
            P5Messages.C2SMessage msg = P5PacketCodec.decodeChecked(normalized, payload, requireTrailer);
            return ValidationResult.ok(msg);
        } catch (GuardException ex) {
            return ValidationResult.fail(ex.rejectCode(), ex.getMessage());
        } catch (RuntimeException ex) {
            return ValidationResult.fail(
                    RejectCode.TRUNCATED_FIELD,
                    "Runtime decode guard caught malformed payload: " + ex.getMessage()
            );
        }
    }

    public static void ensureMinRemaining(PacketReader reader, int needed, RejectCode code, String fieldName)
            throws GuardException {
        if (reader.remaining() < needed) {
            throw new GuardException(
                    code,
                    "Insufficient bytes for " + fieldName + ": need " + needed + ", remaining " + reader.remaining()
            );
        }
    }

    public static boolean readStrictBool8(PacketReader reader, String fieldName) throws GuardException {
        ensureMinRemaining(reader, 1, RejectCode.TRUNCATED_FIELD, fieldName);
        int raw = reader.u8();
        if (raw != 0 && raw != 1) {
            throw new GuardException(
                    RejectCode.VALUE_OUT_OF_RANGE,
                    "Invalid bool8 value for " + fieldName + ": " + raw
            );
        }
        return raw == 1;
    }

    public static int readSigned32(PacketReader reader, String fieldName) throws GuardException {
        ensureMinRemaining(reader, 4, RejectCode.TRUNCATED_FIELD, fieldName);
        return (int) reader.u32();
    }

    public static long readUnsigned32(PacketReader reader, String fieldName) throws GuardException {
        ensureMinRemaining(reader, 4, RejectCode.TRUNCATED_FIELD, fieldName);
        return reader.u32();
    }

    public static long readSigned64(PacketReader reader, String fieldName) throws GuardException {
        ensureMinRemaining(reader, 8, RejectCode.TRUNCATED_FIELD, fieldName);
        return reader.u64();
    }

    public static void expectStructHeader(
            PacketReader reader,
            String expectedFieldName,
            int expectedTypeTag
    ) throws GuardException {
        ensureMinRemaining(reader, 4, RejectCode.TRUNCATED_FIELD, expectedFieldName + ".header");
        int actualFieldTag = reader.u16();
        int actualTypeTag = reader.u16();
        int expectedFieldTag = OpcodeHash.hash16(expectedFieldName);
        if (actualFieldTag != expectedFieldTag) {
            throw new GuardException(
                    RejectCode.WRONG_FIELD_TAG,
                    "Field tag mismatch for " + expectedFieldName + ": got " + actualFieldTag + ", expected " + expectedFieldTag
            );
        }
        if (actualTypeTag != (expectedTypeTag & 0xFFFF)) {
            throw new GuardException(
                    RejectCode.WRONG_TYPE_TAG,
                    "Type tag mismatch for " + expectedFieldName + ": got " + actualTypeTag + ", expected " + expectedTypeTag
            );
        }
    }

    public static int readBoundedContainerCount(
            PacketReader reader,
            String fieldName,
            int expectedTypeTag,
            int maxAllowed
    ) throws GuardException {
        expectStructHeader(reader, fieldName, expectedTypeTag);
        ensureMinRemaining(reader, 4, RejectCode.TRUNCATED_FIELD, fieldName + ".size");
        long rawCount = reader.u32();
        int signedCount = (int) rawCount;
        if (signedCount < 0 || rawCount > maxAllowed) {
            throw new GuardException(
                    RejectCode.NEGATIVE_OR_OVERSIZED_CONTAINER,
                    "Container count out of bounds for " + fieldName + ": raw=" + rawCount + ", max=" + maxAllowed
            );
        }
        return signedCount;
    }

    /**
     * Reads a native AllM::Serializer::BinaryStreamReader UTF-16LE wstring:
     * u16 charCountWithNull (>= 1), followed by (charCountWithNull - 1) UTF-16LE code units
     * and a mandatory trailing 0x0000 UTF-16LE NUL terminator.
     */
    public static String readBoundedWString(
            PacketReader reader,
            String fieldName,
            int minChars,
            int maxChars,
            boolean allowNewline
    ) throws GuardException {
        ensureMinRemaining(reader, 2, RejectCode.TRUNCATED_FIELD, fieldName + ".len");
        int unitsWithNull = reader.u16();
        if (unitsWithNull < 1) {
            throw new GuardException(
                    RejectCode.MALFORMED_UTF16,
                    "UTF-16LE length prefix must be >= 1 (includes NUL terminator) for " + fieldName
            );
        }
        int charUnits = unitsWithNull - 1;
        if (charUnits > maxChars) {
            throw new GuardException(
                    RejectCode.OVERSIZED_STRING,
                    "UTF-16LE string length " + charUnits + " exceeds cap " + maxChars + " for " + fieldName
            );
        }
        if (charUnits < minChars) {
            throw new GuardException(
                    RejectCode.VALUE_OUT_OF_RANGE,
                    "UTF-16LE string length " + charUnits + " below minimum " + minChars + " for " + fieldName
            );
        }
        int byteLen = unitsWithNull * 2;
        ensureMinRemaining(reader, byteLen, RejectCode.MALFORMED_UTF16, fieldName + ".utf16Bytes");
        byte[] raw = reader.bytes(byteLen);
        int termLo = raw[byteLen - 2] & 0xFF;
        int termHi = raw[byteLen - 1] & 0xFF;
        if (termLo != 0 || termHi != 0) {
            throw new GuardException(
                    RejectCode.MALFORMED_UTF16,
                    "Missing trailing UTF-16LE NUL terminator on " + fieldName
            );
        }

        char[] codeUnits = new char[charUnits];
        for (int idx = 0; idx < charUnits; idx++) {
            codeUnits[idx] = (char) ((raw[idx * 2] & 0xFF) | ((raw[idx * 2 + 1] & 0xFF) << 8));
        }
        String decoded = new String(codeUnits);
        validateUtf16CodeUnits(decoded, fieldName, allowNewline);
        return decoded;
    }

    private static void validateUtf16CodeUnits(String text, String fieldName, boolean allowNewline)
            throws GuardException {
        int len = text.length();
        for (int idx = 0; idx < len; idx++) {
            char ch = text.charAt(idx);
            if (ch == '\0') {
                throw new GuardException(
                        RejectCode.EMBEDDED_NUL_OR_CONTROL,
                        "Embedded NUL character rejected in " + fieldName + " at index " + idx
                );
            }
            if (Character.isHighSurrogate(ch)) {
                if (idx + 1 >= len || !Character.isLowSurrogate(text.charAt(idx + 1))) {
                    throw new GuardException(
                            RejectCode.MALFORMED_UTF16,
                            "Unpaired high surrogate in " + fieldName + " at index " + idx
                    );
                }
                idx++;
                continue;
            }
            if (Character.isLowSurrogate(ch)) {
                throw new GuardException(
                        RejectCode.MALFORMED_UTF16,
                        "Unpaired low surrogate in " + fieldName + " at index " + idx
                );
            }
            if (ch < 0x20 || ch == 0x7F) {
                boolean allowedWs = allowNewline && (ch == '\n' || ch == '\r' || ch == '\t');
                if (!allowedWs) {
                    throw new GuardException(
                            RejectCode.EMBEDDED_NUL_OR_CONTROL,
                            "Control character 0x" + Integer.toHexString(ch) + " rejected in " + fieldName
                    );
                }
            }
        }
    }

    /**
     * Finalizes a C2S packet read. Supports both raw serialized bodies (remaining == 0, when
     * {@code requireTrailer == false}) and full client uplink bodies carrying the 3-byte
     * [seq_u8, crc16_hi, crc16_lo] trailer.
     */
    public static void finishUplinkRead(int opcode, byte[] fullPayload, PacketReader reader)
            throws GuardException {
        finishUplinkRead(opcode, fullPayload, reader, false);
    }

    public static void finishUplinkRead(int opcode, byte[] fullPayload, PacketReader reader, boolean requireTrailer)
            throws GuardException {
        int rem = reader.remaining();
        if (rem == 0) {
            if (requireTrailer) {
                throw new GuardException(
                        RejectCode.BAD_ENVELOPE_CHECKSUM,
                        "Missing mandatory 3-byte [seq, crc16] client uplink trailer"
                );
            }
            return;
        }
        if (rem != ENVELOPE_TRAILER_LEN) {
            throw new GuardException(
                    RejectCode.TRAILING_BYTES,
                    "Unexpected trailing byte count: " + rem
            );
        }
        int trailerOffset = fullPayload.length - ENVELOPE_TRAILER_LEN;
        int seq = fullPayload[trailerOffset] & 0xFF;
        int hi = fullPayload[trailerOffset + 1] & 0xFF;
        int lo = fullPayload[trailerOffset + 2] & 0xFF;

        if (Boolean.getBoolean("jfzr.test.legacyUplinks") && hi == 0xAA && lo == 0x55) {
            return;
        }
        int expectedCrc = computeClientUplinkCrc16(opcode, fullPayload, trailerOffset, seq);
        int actualCrc = (hi << 8) | lo;
        if (actualCrc != expectedCrc) {
            throw new GuardException(
                    RejectCode.BAD_ENVELOPE_CHECKSUM,
                    String.format("Invalid C2S CRC-16: got 0x%04X, expected 0x%04X", actualCrc, expectedCrc)
            );
        }
    }

    /**
     * Computes the native polynomial-0x8005 CRC-16 over [totalLen_u16_le, 0x55E0_u16_le,
     * opcode_u16_le, body[0..bodyLen), seq_u8].
     */
    public static int computeClientUplinkCrc16(int opcode, byte[] bodySource, int bodyLen, int seq) {
        int totalFrameLen = FrameCodec.HEADER_LEN + bodyLen + ENVELOPE_TRAILER_LEN;
        int stream = FrameCodec.HASH_NETSTREAM;
        int crc = 0;
        crc = crcStep(crc, totalFrameLen & 0xFF);
        crc = crcStep(crc, (totalFrameLen >>> 8) & 0xFF);
        crc = crcStep(crc, stream & 0xFF);
        crc = crcStep(crc, (stream >>> 8) & 0xFF);
        crc = crcStep(crc, opcode & 0xFF);
        crc = crcStep(crc, (opcode >>> 8) & 0xFF);
        for (int idx = 0; idx < bodyLen; idx++) {
            crc = crcStep(crc, bodySource[idx] & 0xFF);
        }
        crc = crcStep(crc, seq & 0xFF);
        return crc & 0xFFFF;
    }

    private static int crcStep(int currentCrc, int unsignedByte) {
        int acc = (currentCrc ^ (unsignedByte << 8)) & 0xFFFF;
        for (int bit = 0; bit < 8; bit++) {
            if ((acc & 0x8000) != 0) {
                acc = ((acc << 1) ^ 0x8005) & 0xFFFF;
            } else {
                acc = (acc << 1) & 0xFFFF;
            }
        }
        return acc;
    }
}
