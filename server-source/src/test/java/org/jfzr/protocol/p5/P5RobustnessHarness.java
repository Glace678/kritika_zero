package org.jfzr.protocol.p5;

import org.jfzr.feature.p5.P5ProtocolRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Defensive In-Process + 127.0.0.1 Loopback Parser Robustness Harness for kritika_zero.
 * Exercises FrameCodec, PacketReader, NativeScalarCodec, NativeStructuredCodec,
 * P5DecodeGuard, and P5ProtocolRouter across 50,000+ adversarial/malformed frames
 * and emits structured JSON telemetry.
 */
public final class P5RobustnessHarness {

    private record CorpusRecord(int category, boolean authenticated, byte[] frameBytes) {
    }

    public static void main(String[] args) throws Exception {
        Path inProcessCorpus = null;
        Path loopbackCorpus = null;
        for (int idx = 0; idx < args.length; idx++) {
            if ("--in-process-corpus".equals(args[idx]) && idx + 1 < args.length) {
                inProcessCorpus = Path.of(args[++idx]);
            } else if ("--loopback-corpus".equals(args[idx]) && idx + 1 < args.length) {
                loopbackCorpus = Path.of(args[++idx]);
            }
        }
        if (inProcessCorpus == null) {
            throw new IllegalArgumentException("Missing required --in-process-corpus <path>");
        }

        List<CorpusRecord> inProcRecords = loadCorpus(inProcessCorpus);
        List<CorpusRecord> loopRecords = loopbackCorpus != null ? loadCorpus(loopbackCorpus) : List.of();

        long startNs = System.nanoTime();
        long peakHeapBytes = usedHeapBytes();

        long frameCodecDecoded = 0L;
        long frameCodecRejected = 0L;
        long packetReaderExercised = 0L;
        long nativeScalarExercised = 0L;
        long nativeStructuredExercised = 0L;
        long p5GuardAccepted = 0L;
        long p5GuardRejected = 0L;
        long p5RouterAuthDispatched = 0L;
        long p5RouterUnauthDispatched = 0L;
        long uncaughtExceptions = 0L;
        long outOfMemoryErrors = 0L;
        long connectionHangs = 0L;

        Map<Integer, Long> categoryCounts = new LinkedHashMap<>();
        Map<String, Long> frameRejectBreakdown = new LinkedHashMap<>();
        Map<String, Long> p5RejectBreakdown = new LinkedHashMap<>();

        FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);

        try (P5TestFixture fx = P5TestFixture.create()) {
            P5ProtocolRouter.resetTelemetry();

            // Phase A: High-throughput in-process defensive parser stress
            int processed = 0;
            for (CorpusRecord rec : inProcRecords) {
                categoryCounts.merge(rec.category(), 1L, Long::sum);
                try {
                    FrameCodec.Verdict verdict = codec.validate(rec.frameBytes(), rec.frameBytes().length);
                    if (!verdict.ok()) {
                        frameCodecRejected++;
                        String reason = verdict.reject() != null ? verdict.reject().name() : "INVALID_FRAME";
                        frameRejectBreakdown.merge(reason, 1L, Long::sum);
                        continue;
                    }

                    FrameCodec.Decoded dec = codec.tryDecode(rec.frameBytes(), rec.frameBytes().length);
                    if (dec == null || dec.frame() == null) {
                        frameCodecRejected++;
                        frameRejectBreakdown.merge("NULL_DECODE", 1L, Long::sum);
                        continue;
                    }

                    frameCodecDecoded++;
                    Packet pkt = dec.frame();
                    int op = pkt.opcode() & 0xFFFF;
                    byte[] body = pkt.body();

                    // 1. Exercise PacketReader cursor bounds checks
                    exercisePacketReader(body);
                    packetReaderExercised++;

                    // 2. Exercise NativeScalarCodec when applicable
                    if (NativeScalarCodec.supports(op)) {
                        nativeScalarExercised++;
                        try {
                            NativeScalarCodec.decode(pkt);
                        } catch (RuntimeException expectedMalformed) {
                            // Defensive catch: malformed scalar frame cleanly rejected
                        }
                    }

                    // 3. Exercise NativeStructuredCodec when applicable
                    if (NativeStructuredCodec.opcodes().contains(op)) {
                        nativeStructuredExercised++;
                        try {
                            NativeStructuredCodec.decode(op, body);
                        } catch (RuntimeException expectedMalformed) {
                            // Defensive catch: malformed structured frame cleanly rejected
                        }
                    }

                    // 4. Exercise P5DecodeGuard & P5ProtocolRouter
                    P5DecodeGuard.ValidationResult guardRes = P5ProtocolRouter.validateFrame(op, body);
                    if (guardRes.valid()) {
                        p5GuardAccepted++;
                    } else {
                        p5GuardRejected++;
                        p5RejectBreakdown.merge(guardRes.code().name(), 1L, Long::sum);
                    }

                    if (rec.authenticated()) {
                        p5RouterAuthDispatched++;
                        P5ProtocolRouter.handle(fx.context(), fx.authSession(), pkt);
                    } else {
                        p5RouterUnauthDispatched++;
                        P5ProtocolRouter.handle(fx.context(), fx.unauthSession(), pkt);
                    }

                    processed++;
                    if ((processed & 255) == 0) {
                        fx.drainAuthPackets();
                        fx.drainUnauthPackets();
                        peakHeapBytes = Math.max(peakHeapBytes, usedHeapBytes());
                    }
                } catch (OutOfMemoryError oom) {
                    outOfMemoryErrors++;
                } catch (Throwable unexpected) {
                    uncaughtExceptions++;
                }
            }
            fx.drainAuthPackets();
            fx.drainUnauthPackets();

            // Phase B: 127.0.0.1 local loopback TCP framing & parser stress
            if (!loopRecords.isEmpty()) {
                int[] loopMetrics = runLoopbackPhase(fx, loopRecords);
                uncaughtExceptions += loopMetrics[0];
                outOfMemoryErrors += loopMetrics[1];
                connectionHangs += loopMetrics[2];
                fx.drainAuthPackets();
                fx.drainUnauthPackets();
            }
            peakHeapBytes = Math.max(peakHeapBytes, usedHeapBytes());
        }

        long routerErrors = P5ProtocolRouter.errorCount();
        long elapsedMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
        long totalFrames = (long) inProcRecords.size() + loopRecords.size();
        double throughput = (totalFrames * 1000.0d) / elapsedMs;
        double peakHeapMib = peakHeapBytes / (1024.0d * 1024.0d);

        StringBuilder json = new StringBuilder(1024);
        json.append("{\n");
        json.append("  \"suite\": \"P5DefensiveParserRobustnessSuite\",\n");
        json.append("  \"target\": \"in-process + 127.0.0.1 loopback (kritika_zero local decoders)\",\n");
        json.append("  \"total_frames_tested\": ").append(totalFrames).append(",\n");
        json.append("  \"in_process_frames\": ").append(inProcRecords.size()).append(",\n");
        json.append("  \"loopback_tcp_frames\": ").append(loopRecords.size()).append(",\n");
        json.append("  \"frame_codec_decoded\": ").append(frameCodecDecoded).append(",\n");
        json.append("  \"frame_codec_rejected\": ").append(frameCodecRejected).append(",\n");
        json.append("  \"packet_reader_exercised\": ").append(packetReaderExercised).append(",\n");
        json.append("  \"native_scalar_exercised\": ").append(nativeScalarExercised).append(",\n");
        json.append("  \"native_structured_exercised\": ").append(nativeStructuredExercised).append(",\n");
        json.append("  \"p5_guard_accepted\": ").append(p5GuardAccepted).append(",\n");
        json.append("  \"p5_guard_rejected\": ").append(p5GuardRejected).append(",\n");
        json.append("  \"p5_router_auth_dispatched\": ").append(p5RouterAuthDispatched).append(",\n");
        json.append("  \"p5_router_unauth_dispatched\": ").append(p5RouterUnauthDispatched).append(",\n");
        json.append("  \"p5_router_internal_errors\": ").append(routerErrors).append(",\n");
        json.append("  \"uncaught_exceptions\": ").append(uncaughtExceptions).append(",\n");
        json.append("  \"out_of_memory_errors\": ").append(outOfMemoryErrors).append(",\n");
        json.append("  \"connection_hangs\": ").append(connectionHangs).append(",\n");
        json.append("  \"elapsed_ms\": ").append(elapsedMs).append(",\n");
        json.append("  \"throughput_frames_per_sec\": ").append(String.format("%.1f", throughput)).append(",\n");
        json.append("  \"peak_jvm_heap_mib\": ").append(String.format("%.2f", peakHeapMib)).append(",\n");
        json.append("  \"category_counts\": ").append(formatIntMap(categoryCounts)).append(",\n");
        json.append("  \"frame_codec_reject_breakdown\": ").append(formatStrMap(frameRejectBreakdown)).append(",\n");
        json.append("  \"p5_guard_reject_breakdown\": ").append(formatStrMap(p5RejectBreakdown)).append("\n");
        json.append("}");
        System.out.println(json);

        if (uncaughtExceptions > 0 || outOfMemoryErrors > 0 || connectionHangs > 0 || routerErrors > 0) {
            System.exit(2);
        }
    }

    private static void exercisePacketReader(byte[] body) {
        PacketReader reader = new PacketReader(body);
        try {
            if (reader.remaining() >= 1) {
                reader.u8();
            }
            if (reader.remaining() >= 2) {
                reader.u16();
            }
            if (reader.remaining() >= 4) {
                reader.u32();
            }
            if (reader.remaining() >= 8) {
                reader.u64();
            }
        } catch (RuntimeException ignored) {
            // PacketReader bounds check verified
        }
    }

    private static int[] runLoopbackPhase(P5TestFixture fx, List<CorpusRecord> records) throws Exception {
        AtomicInteger uncaught = new AtomicInteger();
        AtomicInteger ooms = new AtomicInteger();
        AtomicInteger hangs = new AtomicInteger();

        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(loopback, 0), 64);
            server.setSoTimeout(3000);
            int port = server.getLocalPort();

            int batchSize = 64;
            int totalBatches = (records.size() + batchSize - 1) / batchSize;
            CountDownLatch doneLatch = new CountDownLatch(1);

            Thread acceptThread = new Thread(() -> {
                FrameCodec streamCodec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
                for (int batchIdx = 0; batchIdx < totalBatches; batchIdx++) {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(2000);
                        InputStream in = client.getInputStream();
                        OutputStream out = client.getOutputStream();
                        ByteArrayOutputStream accum = new ByteArrayOutputStream(2048);
                        byte[] chunk = new byte[1024];
                        int n;
                        while ((n = in.read(chunk)) != -1) {
                            accum.write(chunk, 0, n);
                            if (accum.size() > 65536) {
                                // Defensive stream cap against unbounded malformed frame flood
                                accum.reset();
                                break;
                            }
                        }
                        byte[] buf = accum.toByteArray();
                        int offset = 0;
                        while (offset + 4 <= buf.length) {
                            int recLen = ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                            offset += 4;
                            if (recLen < 0 || offset + recLen > buf.length) {
                                break;
                            }
                            byte[] frame = Arrays.copyOfRange(buf, offset, offset + recLen);
                            offset += recLen;
                            FrameCodec.Verdict verdict = streamCodec.validate(frame, frame.length);
                            if (!verdict.ok()) {
                                continue;
                            }
                            FrameCodec.Decoded dec = streamCodec.tryDecode(frame, frame.length);
                            if (dec == null || dec.frame() == null || dec.consumed() <= 0) {
                                continue;
                            }
                            P5ProtocolRouter.handle(fx.context(), fx.authSession(), dec.frame());
                        }
                        out.write(0x01);
                        out.flush();
                    } catch (OutOfMemoryError oom) {
                        ooms.incrementAndGet();
                    } catch (Throwable err) {
                        uncaught.incrementAndGet();
                    }
                }
                doneLatch.countDown();
            }, "p5-loopback-guard");
            acceptThread.setDaemon(true);
            acceptThread.start();

            for (int batchIdx = 0; batchIdx < totalBatches; batchIdx++) {
                int start = batchIdx * batchSize;
                int end = Math.min(records.size(), start + batchSize);
                try (Socket sock = new Socket()) {
                    sock.connect(new InetSocketAddress(loopback, port), 2000);
                    sock.setSoTimeout(2000);
                    sock.setTcpNoDelay(true);
                    OutputStream out = sock.getOutputStream();
                    byte[] lenHdr = new byte[4];
                    for (int idx = start; idx < end; idx++) {
                        byte[] rawFrame = records.get(idx).frameBytes();
                        ByteBuffer.wrap(lenHdr).order(ByteOrder.LITTLE_ENDIAN).putInt(rawFrame.length);
                        out.write(lenHdr);
                        out.write(rawFrame);
                    }
                    sock.shutdownOutput();
                    int ack = sock.getInputStream().read();
                    if (ack != 0x01) {
                        hangs.incrementAndGet();
                    }
                } catch (Exception ex) {
                    hangs.incrementAndGet();
                }
            }

            if (!doneLatch.await(10, TimeUnit.SECONDS)) {
                hangs.incrementAndGet();
            }
        }
        return new int[]{uncaught.get(), ooms.get(), hangs.get()};
    }

    private static List<CorpusRecord> loadCorpus(Path path) throws Exception {
        List<CorpusRecord> list = new ArrayList<>(60000);
        try (DataInputStream dis = new DataInputStream(new FileInputStream(path.toFile()))) {
            byte[] header = new byte[6];
            while (true) {
                int read = dis.read(header, 0, 1);
                if (read == -1) {
                    break;
                }
                dis.readFully(header, 1, 5);
                int cat = header[0] & 0xFF;
                boolean auth = (header[1] & 0xFF) != 0;
                int len = ByteBuffer.wrap(header, 2, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                if (len < 0 || len > 131072) {
                    throw new IllegalStateException("Invalid corpus frame length: " + len);
                }
                byte[] payload = new byte[len];
                dis.readFully(payload);
                list.add(new CorpusRecord(cat, auth, payload));
            }
        }
        return list;
    }

    private static long usedHeapBytes() {
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    private static String formatIntMap(Map<Integer, Long> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<Integer, Long> entry : map.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append("\"").append(entry.getKey()).append("\": ").append(entry.getValue());
        }
        sb.append("}");
        return sb.toString();
    }

    private static String formatStrMap(Map<String, Long> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Long> entry : map.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append("\"").append(entry.getKey()).append("\": ").append(entry.getValue());
        }
        sb.append("}");
        return sb.toString();
    }
}
