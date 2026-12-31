package org.jfzr.zenith;

import java.util.Arrays;
import java.util.Random;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.ReplayDetectedException;
import org.jfzr.crypto.ReplayWindow;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.crypto.SboxCryptorGenerator;
import org.jfzr.protocol.FrameCodec;

/** Standalone regression test for L045 SboxCryptor bounds, replay window, and exception safety. */
public final class L045SboxReplayAndBoundsTest {
  private static final int DEFAULT_SEED = 0xF8F2F2F8;
  private static final int REPLAY_DELTA = 185;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static int referenceRowOf(int c) {
    int b1 = (c >>> 8) & 0xFF;
    int b2 = (c >>> 16) & 0xFF;
    int b3 = (c >>> 24) & 0xFF;
    int sum = c + 4 + ((73 * b1) ^ 21) + ((73 * b2) ^ 21) + ((73 * b3) ^ 21);
    return sum & 0xFF;
  }

  private static void testVanillaVectorsAndRowFormula() {
    SboxCryptorGenerator.verify();
    require(
        SboxCryptor.MAX_CHUNK_BYTES == FrameCodec.MAX_FRAME_BYTES,
        "MAX_CHUNK_BYTES must align with FrameCodec.MAX_FRAME_BYTES (1 MiB)");

    int[] probes = {
      0, 1, 255, 256, DEFAULT_SEED, DEFAULT_SEED + REPLAY_DELTA, Integer.MAX_VALUE, Integer.MIN_VALUE, -1
    };
    for (int k : probes) {
      require(SboxCryptor.rowOf(k) == referenceRowOf(k), "rowOf mismatch at k=" + k);
    }

    byte[] plain = new byte[512];
    new Random(45L).nextBytes(plain);
    SboxCryptor enc = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    SboxCryptor dec = SboxCryptor.forClientUplink(DEFAULT_SEED);
    byte[] cipher = enc.encode(plain, 0, plain.length);
    byte[] roundTrip = dec.decode(cipher, 0, cipher.length);
    require(Arrays.equals(plain, roundTrip), "vanilla roundTrip mismatch");
    require(enc.counter() == DEFAULT_SEED + plain.length, "enc counter mismatch");
    require(dec.counter() == DEFAULT_SEED + plain.length, "dec counter mismatch");
    require(enc.frameCount() == 1L && dec.frameCount() == 1L, "frameCount mismatch");

    byte[] inPlace = plain.clone();
    SboxCryptor enc2 = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    SboxCryptor dec2 = SboxCryptor.forClientUplink(DEFAULT_SEED);
    enc2.encodeInPlace(inPlace, 0, inPlace.length);
    require(Arrays.equals(cipher, inPlace), "encodeInPlace mismatch");
    dec2.decodeInPlace(inPlace, 0, inPlace.length);
    require(Arrays.equals(plain, inPlace), "decodeInPlace mismatch");
  }

  private static void testReplayAt185ByteDeltaBlockedWithoutStatePollution() {
    for (int i = 0; i < 8; i++) {
      require(
          SboxCryptor.rowOf(DEFAULT_SEED + i) == SboxCryptor.rowOf(DEFAULT_SEED + REPLAY_DELTA + i),
          "expected identical rowOf at 185-byte delta for byte " + i);
    }

    byte[] sensitivePlain = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88};
    byte[] fillerPlain = new byte[REPLAY_DELTA - sensitivePlain.length];
    new Random(99L).nextBytes(fillerPlain);
    byte[] followUpPlain = {0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11};

    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    byte[] firstCipher = clientEnc.encode(sensitivePlain, 0, sensitivePlain.length);
    byte[] fillerCipher = clientEnc.encode(fillerPlain, 0, fillerPlain.length);
    byte[] followUpCipher = clientEnc.encode(followUpPlain, 0, followUpPlain.length);

    // Baseline raw decode confirms the underlying 185-byte replay produces identical plaintext.
    SboxCryptor rawDec = SboxCryptor.forClientUplink(DEFAULT_SEED);
    byte[] rawFirst = rawDec.decode(firstCipher, 0, firstCipher.length);
    rawDec.decode(fillerCipher, 0, fillerCipher.length);
    byte[] rawReplayed = rawDec.decode(firstCipher, 0, firstCipher.length);
    require(Arrays.equals(rawFirst, rawReplayed), "raw 185-byte replay must be identical");

    // Checked uplink decoder rejects the replayed 8-byte block and preserves counter & buffer.
    SboxCryptor checkedDec = SboxCryptor.forClientUplinkWithReplayWindow(DEFAULT_SEED);
    byte[] decFirst = checkedDec.decodeFrameChecked(firstCipher, 0, firstCipher.length);
    require(Arrays.equals(sensitivePlain, decFirst), "first checked frame mismatch");
    byte[] decFiller = checkedDec.decodeFrameChecked(fillerCipher, 0, fillerCipher.length);
    require(Arrays.equals(fillerPlain, decFiller), "filler checked frame mismatch");

    int counterBeforeReplay = checkedDec.counter();
    long framesBeforeReplay = checkedDec.frameCount();
    require(counterBeforeReplay == DEFAULT_SEED + REPLAY_DELTA, "counter should be at +185");

    byte[] replayBuf = firstCipher.clone();
    boolean rejected = false;
    try {
      checkedDec.decodeFrameCheckedInPlace(replayBuf, 0, replayBuf.length);
    } catch (ReplayDetectedException expected) {
      rejected = true;
      require(expected.startRow() == SboxCryptor.rowOf(counterBeforeReplay), "startRow mismatch");
      require(expected.length() == replayBuf.length, "length mismatch");
      require(expected.counter() == counterBeforeReplay, "counter snapshot mismatch");
    }
    require(rejected, "185-byte replay must throw ReplayDetectedException");
    require(checkedDec.counter() == counterBeforeReplay, "counter polluted on replay rejection");
    require(checkedDec.frameCount() == framesBeforeReplay, "frameCount polluted on replay rejection");
    require(Arrays.equals(firstCipher, replayBuf), "input buffer mutated on replay rejection");
    require(checkedDec.replayWindow().rejectedCount() == 1L, "rejectedCount should be 1");

    // Stream remains synchronized for the legitimate next frame.
    byte[] decFollowUp = checkedDec.decodeFrameChecked(followUpCipher, 0, followUpCipher.length);
    require(Arrays.equals(followUpPlain, decFollowUp), "follow-up frame corrupted after rejection");
  }

  private static void testHeartbeatExemptionAndRingBufferEviction() {
    SboxCryptor dec = SboxCryptor.forClientUplinkWithReplayWindow(DEFAULT_SEED);
    byte[] heartbeat2B = {0x37, 0x02};
    dec.decodeFrameChecked(heartbeat2B, 0, 2);
    // Advance counter by 256 so rowOf matches while keeping length == 2 (< minTrackedBytes).
    byte[] pad = new byte[254];
    dec.decodeFrameChecked(pad, 0, pad.length);
    dec.decodeFrameChecked(heartbeat2B, 0, 2);
    require(dec.replayWindow().rejectedCount() == 0L, "2-byte heartbeat must not be rejected");

    // Ring buffer capacity is bounded to 64; inserting 65 distinct frames evicts the oldest.
    ReplayWindow window = new ReplayWindow(ReplayWindow.DEFAULT_CAPACITY, ReplayWindow.DEFAULT_MIN_TRACKED_BYTES);
    byte[] oldest = {1, 2, 3, 4, 5, 6, 7, 8};
    require(window.checkAndRecord(10, oldest, 0, oldest.length), "oldest insert should succeed");
    for (int i = 1; i <= ReplayWindow.DEFAULT_CAPACITY; i++) {
      byte[] distinct = {(byte) i, (byte) (i >> 8), 9, 10, 11, 12, 13, 14};
      require(window.checkAndRecord(10, distinct, 0, distinct.length), "distinct insert " + i);
    }
    require(window.size() == ReplayWindow.DEFAULT_CAPACITY, "window size must stay bounded at 64");
    require(!window.contains(10, oldest, 0, oldest.length), "oldest entry should be evicted");
  }

  private static void testMaxChunkBoundsAndStrongExceptionSafety() {
    int max = SboxCryptor.MAX_CHUNK_BYTES;
    byte[] exactMax = new byte[max];
    exactMax[0] = 0x5A;
    exactMax[max - 1] = (byte) 0xA5;

    SboxCryptor enc = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    SboxCryptor dec = SboxCryptor.forClientUplink(DEFAULT_SEED);
    byte[] cipher = enc.encode(exactMax, 0, max);
    byte[] plain = dec.decode(cipher, 0, max);
    require(Arrays.equals(exactMax, plain), "1 MiB exact boundary round-trip failed");

    byte[] oversized = new byte[max + 1];
    oversized[0] = 0x12;
    oversized[max] = 0x34;
    byte[] oversizedSnapshot = oversized.clone();

    int encCounter = enc.counter();
    long encFrames = enc.frameCount();
    assertThrowsIllegalArgument(() -> enc.encode(oversized, 0, max + 1), "encode >1MiB");
    assertThrowsIllegalArgument(() -> enc.encodeInPlace(oversized, 0, max + 1), "encodeInPlace >1MiB");
    require(enc.counter() == encCounter && enc.frameCount() == encFrames, "enc state mutated on >1MiB");

    int decCounter = dec.counter();
    long decFrames = dec.frameCount();
    assertThrowsIllegalArgument(() -> dec.decode(oversized, 0, max + 1), "decode >1MiB");
    assertThrowsIllegalArgument(() -> dec.decodeInPlace(oversized, 0, max + 1), "decodeInPlace >1MiB");
    assertThrowsIllegalArgument(() -> dec.decodeFrameChecked(oversized, 0, max + 1), "decodeFrameChecked >1MiB");
    assertThrowsIllegalArgument(
        () -> dec.decodeFrameCheckedInPlace(oversized, 0, max + 1), "decodeFrameCheckedInPlace >1MiB");
    require(dec.counter() == decCounter && dec.frameCount() == decFrames, "dec state mutated on >1MiB");
    require(Arrays.equals(oversizedSnapshot, oversized), "oversized buffer mutated on rejection");
  }

  private static void testZeroLengthCounterWrapAndFragmentedParity() {
    SboxCryptor encZero = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    SboxCryptor decZero = SboxCryptor.forClientUplinkWithReplayWindow(DEFAULT_SEED);
    byte[] empty = new byte[0];
    require(encZero.encode(empty, 0, 0).length == 0, "zero-length encode failed");
    require(decZero.decodeFrameChecked(empty, 0, 0).length == 0, "zero-length decodeFrameChecked failed");
    require(encZero.counter() == DEFAULT_SEED && decZero.counter() == DEFAULT_SEED, "zero-length moved counter");

    int[] wrapSeeds = {Integer.MAX_VALUE - 32, -16};
    byte[] sample = new byte[128];
    new Random(777L).nextBytes(sample);
    for (int seed : wrapSeeds) {
      SboxCryptor enc = SboxCryptor.forServerDownlink(seed);
      SboxCryptor dec = SboxCryptor.forClientUplink(seed);
      byte[] cipher = enc.encode(sample, 0, sample.length);
      byte[] plain = dec.decode(cipher, 0, cipher.length);
      require(Arrays.equals(sample, plain), "counter wrap round-trip failed for seed=" + seed);
      require(enc.counter() == seed + sample.length, "enc counter wrap mismatch");
      require(dec.counter() == seed + sample.length, "dec counter wrap mismatch");
    }

    // Fragmented streaming decryption must match whole-buffer decryption byte-for-byte.
    byte[] streamPlain = new byte[1024];
    new Random(2026L).nextBytes(streamPlain);
    byte[] streamCipher = SboxCryptor.forServerDownlink(DEFAULT_SEED).encode(streamPlain, 0, streamPlain.length);
    byte[] wholeDec = SboxCryptor.forClientUplink(DEFAULT_SEED).decode(streamCipher, 0, streamCipher.length);

    SboxCryptor splitDec = SboxCryptor.forClientUplink(DEFAULT_SEED);
    byte[] splitOut = new byte[streamCipher.length];
    int[] chunkSizes = {0, 1, 7, 13, 255, 256, 17, 475};
    int pos = 0;
    for (int size : chunkSizes) {
      byte[] part = splitDec.decode(streamCipher, pos, size);
      System.arraycopy(part, 0, splitOut, pos, size);
      pos += size;
    }
    require(pos == streamCipher.length, "chunk sizes must sum to 1024");
    require(Arrays.equals(wholeDec, splitOut), "fragmented decryption diverged from whole decryption");
    require(Arrays.equals(streamPlain, splitOut), "fragmented decryption diverged from plaintext");
  }

  private static void testDirectionAndOutOfBoundsExceptionSafety() {
    SboxCryptor downlink = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    byte[] buf = {1, 2, 3, 4, 5, 6, 7, 8};
    byte[] snap = buf.clone();
    boolean dirRejected = false;
    try {
      downlink.decodeFrameCheckedInPlace(buf, 0, buf.length);
    } catch (IllegalStateException expected) {
      dirRejected = true;
    }
    require(dirRejected, "decodeFrameCheckedInPlace on downlink cryptor must throw IllegalStateException");
    require(downlink.counter() == DEFAULT_SEED && downlink.frameCount() == 0L, "downlink state mutated");
    require(Arrays.equals(snap, buf), "downlink buffer mutated on direction error");

    SboxCryptor uplink = SboxCryptor.forClientUplinkWithReplayWindow(DEFAULT_SEED);
    boolean oobRejected = false;
    try {
      uplink.decodeFrameCheckedInPlace(buf, 4, 8);
    } catch (IndexOutOfBoundsException expected) {
      oobRejected = true;
    }
    require(oobRejected, "out-of-bounds slice must throw IndexOutOfBoundsException");
    require(uplink.counter() == DEFAULT_SEED && uplink.frameCount() == 0L, "uplink state mutated on OOB");
    require(Arrays.equals(snap, buf), "uplink buffer mutated on OOB");

    // fresh() must isolate replay window and reset counters.
    SboxCryptor freshUplink = (SboxCryptor) uplink.fresh();
    require(freshUplink.counter() == DEFAULT_SEED && freshUplink.frameCount() == 0L, "fresh reset failed");
    require(freshUplink.replayWindow() != uplink.replayWindow(), "fresh must not share ReplayWindow");
  }

  private static void testPolymorphicReplayWindowEnforcement() {
    byte[] sensitivePlain = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88};
    byte[] fillerPlain = new byte[REPLAY_DELTA - sensitivePlain.length];
    new Random(145L).nextBytes(fillerPlain);
    byte[] followUpPlain = {0x2A, 0x2B, 0x2C, 0x2D, 0x2E, 0x2F, 0x30, 0x31};

    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    byte[] firstCipher = clientEnc.encode(sensitivePlain, 0, sensitivePlain.length);
    byte[] fillerCipher = clientEnc.encode(fillerPlain, 0, fillerPlain.length);
    byte[] followUpCipher = clientEnc.encode(followUpPlain, 0, followUpPlain.length);

    // 1. Polymorphic ICryptor.decode(...) on forClientUplinkWithReplayWindow blocks 185-byte replay.
    ICryptor polyDecode = SboxCryptor.forClientUplinkWithReplayWindow(DEFAULT_SEED);
    verifyPolymorphicDecodeBlocksReplay(
        polyDecode, firstCipher, sensitivePlain, fillerCipher, fillerPlain, followUpCipher, followUpPlain);

    // 2. Polymorphic ICryptor.decodeInPlace(...) on CryptorFactory.clientUplinkWithReplayWindow blocks replay.
    ICryptor factoryInPlace = CryptorFactory.clientUplinkWithReplayWindow(DEFAULT_SEED);
    verifyPolymorphicDecodeInPlaceBlocksReplay(
        factoryInPlace, firstCipher, sensitivePlain, fillerCipher, fillerPlain, followUpCipher, followUpPlain);

    // 3. fresh() preserves ReplayWindow enforcement on polymorphic decodeInPlace.
    ICryptor freshFactory = factoryInPlace.fresh();
    verifyPolymorphicDecodeInPlaceBlocksReplay(
        freshFactory, firstCipher, sensitivePlain, fillerCipher, fillerPlain, followUpCipher, followUpPlain);
  }

  private static void testPolymorphicHeartbeatAndUnwindowedParity() {
    // 1. Zero-length and 2-byte heartbeat frames remain exempted through ICryptor.decode / decodeInPlace.
    ICryptor hbCryptor = CryptorFactory.clientUplinkWithReplayWindow(DEFAULT_SEED);
    SboxCryptor hbSbox = (SboxCryptor) hbCryptor;
    byte[] empty = new byte[0];
    require(hbCryptor.decode(empty, 0, 0).length == 0, "ICryptor.decode zero-length failed");
    hbCryptor.decodeInPlace(empty, 0, 0);
    require(hbSbox.counter() == DEFAULT_SEED, "zero-length moved counter via ICryptor");

    byte[] hb = {0x37, 0x02};
    hbCryptor.decode(hb, 0, 2);
    byte[] pad = new byte[254];
    hbCryptor.decodeInPlace(pad, 0, pad.length);
    byte[] hbCopy = hb.clone();
    hbCryptor.decodeInPlace(hbCopy, 0, 2);
    require(hbSbox.replayWindow().rejectedCount() == 0L, "2-byte heartbeat rejected via ICryptor");

    // 2. Unwindowed CryptorFactory.clientUplink(seed) preserves streaming chunk parity and null window.
    ICryptor unwindowed = CryptorFactory.clientUplink(DEFAULT_SEED);
    require(((SboxCryptor) unwindowed).replayWindow() == null, "clientUplink must remain unwindowed");
    byte[] streamPlain = new byte[512];
    new Random(2027L).nextBytes(streamPlain);
    byte[] streamCipher = CryptorFactory.serverDownlink(DEFAULT_SEED).encode(streamPlain, 0, streamPlain.length);
    byte[] splitOut = new byte[streamCipher.length];
    int[] chunks = {0, 1, 3, 17, 185, 64, 242};
    int pos = 0;
    for (int sz : chunks) {
      byte[] piece = unwindowed.decode(streamCipher, pos, sz);
      System.arraycopy(piece, 0, splitOut, pos, sz);
      pos += sz;
    }
    require(pos == streamCipher.length, "unwindowed chunk sizes must sum to 512");
    require(Arrays.equals(streamPlain, splitOut), "unwindowed streaming decode mismatch");
  }

  private static void verifyPolymorphicDecodeBlocksReplay(
      ICryptor cryptor,
      byte[] firstCipher,
      byte[] sensitivePlain,
      byte[] fillerCipher,
      byte[] fillerPlain,
      byte[] followUpCipher,
      byte[] followUpPlain) {
    SboxCryptor sbox = (SboxCryptor) cryptor;
    require(sbox.replayWindow() != null, "expected non-null ReplayWindow");
    require(Arrays.equals(sensitivePlain, cryptor.decode(firstCipher, 0, firstCipher.length)), "first decode");
    require(Arrays.equals(fillerPlain, cryptor.decode(fillerCipher, 0, fillerCipher.length)), "filler decode");
    require(sbox.replayWindow().size() == 2, "windowSize should record both frames");

    int counterBefore = sbox.counter();
    long framesBefore = sbox.frameCount();
    byte[] replayInput = firstCipher.clone();
    boolean rejected = false;
    try {
      cryptor.decode(replayInput, 0, replayInput.length);
    } catch (ReplayDetectedException expected) {
      rejected = true;
      require(expected.startRow() == SboxCryptor.rowOf(counterBefore), "poly decode startRow mismatch");
      require(expected.length() == replayInput.length, "poly decode length mismatch");
      require(expected.counter() == counterBefore, "poly decode counter snapshot mismatch");
    }
    require(rejected, "ICryptor.decode must reject 185-byte replay when ReplayWindow is configured");
    require(sbox.counter() == counterBefore, "ICryptor.decode polluted counter on replay");
    require(sbox.frameCount() == framesBefore, "ICryptor.decode polluted frameCount on replay");
    require(Arrays.equals(firstCipher, replayInput), "ICryptor.decode mutated input on replay");
    require(sbox.replayWindow().rejectedCount() == 1L, "rejectedCount mismatch on ICryptor.decode");

    byte[] nextPlain = cryptor.decode(followUpCipher, 0, followUpCipher.length);
    require(Arrays.equals(followUpPlain, nextPlain), "follow-up decode corrupted after ICryptor.decode rejection");
  }

  private static void verifyPolymorphicDecodeInPlaceBlocksReplay(
      ICryptor cryptor,
      byte[] firstCipher,
      byte[] sensitivePlain,
      byte[] fillerCipher,
      byte[] fillerPlain,
      byte[] followUpCipher,
      byte[] followUpPlain) {
    SboxCryptor sbox = (SboxCryptor) cryptor;
    require(sbox.replayWindow() != null, "expected non-null ReplayWindow");

    byte[] firstBuf = firstCipher.clone();
    cryptor.decodeInPlace(firstBuf, 0, firstBuf.length);
    require(Arrays.equals(sensitivePlain, firstBuf), "first decodeInPlace mismatch");

    byte[] fillerBuf = fillerCipher.clone();
    cryptor.decodeInPlace(fillerBuf, 0, fillerBuf.length);
    require(Arrays.equals(fillerPlain, fillerBuf), "filler decodeInPlace mismatch");
    require(sbox.replayWindow().size() == 2, "windowSize should be 2 after decodeInPlace");

    int counterBefore = sbox.counter();
    long framesBefore = sbox.frameCount();
    // Embed replay ciphertext at a non-zero offset with sentinel bytes to verify zero buffer mutation.
    byte[] paddedReplay = new byte[firstCipher.length + 4];
    paddedReplay[0] = (byte) 0xAA;
    paddedReplay[1] = (byte) 0xBB;
    System.arraycopy(firstCipher, 0, paddedReplay, 2, firstCipher.length);
    paddedReplay[paddedReplay.length - 2] = (byte) 0xCC;
    paddedReplay[paddedReplay.length - 1] = (byte) 0xDD;
    byte[] paddedSnapshot = paddedReplay.clone();

    boolean rejected = false;
    try {
      cryptor.decodeInPlace(paddedReplay, 2, firstCipher.length);
    } catch (ReplayDetectedException expected) {
      rejected = true;
      require(expected.startRow() == SboxCryptor.rowOf(counterBefore), "inPlace startRow mismatch");
      require(expected.length() == firstCipher.length, "inPlace length mismatch");
      require(expected.counter() == counterBefore, "inPlace counter snapshot mismatch");
    }
    require(rejected, "ICryptor.decodeInPlace must reject 185-byte replay when ReplayWindow is configured");
    require(sbox.counter() == counterBefore, "ICryptor.decodeInPlace polluted counter on replay");
    require(sbox.frameCount() == framesBefore, "ICryptor.decodeInPlace polluted frameCount on replay");
    require(Arrays.equals(paddedSnapshot, paddedReplay), "ICryptor.decodeInPlace mutated buffer on replay");
    require(sbox.replayWindow().rejectedCount() == 1L, "rejectedCount mismatch on ICryptor.decodeInPlace");

    byte[] nextBuf = followUpCipher.clone();
    cryptor.decodeInPlace(nextBuf, 0, nextBuf.length);
    require(Arrays.equals(followUpPlain, nextBuf), "follow-up decodeInPlace corrupted after rejection");
  }

  private static void assertThrowsIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("expected IllegalArgumentException for " + label);
  }

  public static void main(String[] args) {
    testVanillaVectorsAndRowFormula();
    testReplayAt185ByteDeltaBlockedWithoutStatePollution();
    testHeartbeatExemptionAndRingBufferEviction();
    testMaxChunkBoundsAndStrongExceptionSafety();
    testZeroLengthCounterWrapAndFragmentedParity();
    testDirectionAndOutOfBoundsExceptionSafety();
    testPolymorphicReplayWindowEnforcement();
    testPolymorphicHeartbeatAndUnwindowedParity();
    System.out.println("PASS: L045SboxReplayAndBoundsTest (all 8 suites passed)");
  }
}
