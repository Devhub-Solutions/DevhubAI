package vn.io.devhub.qwen.gate;

import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.QwenFfmException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test gate bộ nhớ — pure JVM (engine giả + probe giả), không cần libqwen_rs_core.
 * Chứng minh: thiếu RAM → từ chối sạch (không đụng native); đủ RAM → đi qua;
 * slot model giữ đến close; run tuần tự theo maxRuns; hàng đợi chờ RAM.
 */
class MemoryGateTest {

    /** Probe giả với giá trị thay đổi được lúc runtime. */
    static final class FakeProbe implements MemoryProbe {
        volatile long bytes = Long.MAX_VALUE;
        final AtomicLong reads = new AtomicLong();
        volatile long lowForFirstReads = 0;
        volatile long lowBytes = 0;

        @Override
        public long availableBytes() {
            long n = reads.incrementAndGet();
            if (lowForFirstReads > 0 && n <= lowForFirstReads) {
                return lowBytes;
            }
            return bytes;
        }
    }

    private static MemoryGateOptions fastOptions() {
        // timeout ngắn để test nhanh nhưng vẫn đủ dư cho CI chậm
        return MemoryGateOptions.builder()
                .waitTimeoutMs(400)
                .pollIntervalMs(10)
                .build();
    }

    // ------------------------------------------------------------------ load

    @Test
    void loadModelDeniedWhenMemoryLow() {
        FakeEngine engine = new FakeEngine();
        FakeProbe probe = new FakeProbe();
        probe.bytes = 100L << 20; // 100 MB
        MemoryGate gate = MemoryGate.create(
                MemoryGateOptions.builder().modelSizeBytes(1L << 30).autoReserve(false)
                        .reserveBytes(512L << 20).waitTimeoutMs(120).pollIntervalMs(10).build(),
                probe);
        try (QwenEngineSpi gated = new GatedEngine(engine, gate, gate.options())) {
            assertThatThrownBy(() -> gated.loadModel(Path.of("stub:big")))
                    .isInstanceOfSatisfying(QwenFfmException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCodes.ERR_MEM_GATE))
                    .hasMessageContaining("1.5 GB") // 1024 MB model + 512 MB reserve
                    .hasMessageContaining("100 MB");
            assertThat(engine.loadCalls.get()).isZero(); // không đụng native
            assertThat(gate.stats().loadsDeniedLowMem).isEqualTo(1);
        }
    }

    @Test
    void loadModelGrantedThenSlotHeldUntilClose() {
        FakeEngine e1 = new FakeEngine();
        FakeEngine e2 = new FakeEngine();
        FakeProbe probe = new FakeProbe();
        probe.bytes = 5L << 30;
        MemoryGate gate = MemoryGate.create(fastOptions(), probe);

        try (QwenEngineSpi first = new GatedEngine(e1, gate, gate.options())) {
            first.loadModel(Path.of("stub:first"));
            assertThat(e1.loadCalls.get()).isEqualTo(1);

            // engine thứ hai cùng gate: slot bị giữ → hết hạn chờ → ERR_GATE_TIMEOUT
            try (QwenEngineSpi second = new GatedEngine(e2, gate, gate.options())) {
                long t0 = System.nanoTime();
                assertThatThrownBy(() -> second.loadModel(Path.of("stub:second")))
                        .isInstanceOfSatisfying(QwenFfmException.class,
                                e -> assertThat(e.code()).isEqualTo(ErrorCodes.ERR_GATE_TIMEOUT));
                long waitedMs = (System.nanoTime() - t0) / 1_000_000;
                assertThat(waitedMs).isGreaterThanOrEqualTo(300);
                assertThat(e2.loadCalls.get()).isZero();
            }
        }
        // close() engine 1 → slot trả về → load lại thành công
        try (QwenEngineSpi second = new GatedEngine(e2, gate, gate.options())) {
            second.loadModel(Path.of("stub:second"));
            assertThat(e2.loadCalls.get()).isEqualTo(1);
        }
        assertThat(gate.stats().loadsGranted).isEqualTo(2);
    }

    @Test
    void loadFailureReleasesSlotImmediately() {
        FakeEngine engine = new FakeEngine() {
            @Override
            public void loadModel(Path modelPath) {
                loadCalls.incrementAndGet();
                throw new IllegalStateException("model hỏng");
            }
        };
        FakeProbe probe = new FakeProbe();
        probe.bytes = 5L << 30;
        MemoryGate gate = MemoryGate.create(fastOptions(), probe);
        try (QwenEngineSpi gated = new GatedEngine(engine, gate, gate.options())) {
            assertThatThrownBy(() -> gated.loadModel(Path.of("stub:broken")))
                    .isInstanceOf(IllegalStateException.class);
        }
        // slot đã trả → engine khác load được ngay (không kẹt slot ma)
        FakeEngine other = new FakeEngine();
        try (QwenEngineSpi gated2 = new GatedEngine(other, gate, gate.options())) {
            gated2.loadModel(Path.of("stub:next"));
            assertThat(other.loadCalls.get()).isEqualTo(1);
        }
    }

    // ------------------------------------------------------------------- run

    @Test
    void runDeniedWhenMemoryLow() {
        FakeEngine engine = new FakeEngine();
        FakeProbe probe = new FakeProbe();
        probe.bytes = 50L << 20;
        MemoryGate gate = MemoryGate.create(
                MemoryGateOptions.builder().minFreeBytesToRun(192L << 20)
                        .waitTimeoutMs(120).pollIntervalMs(10).build(),
                probe);
        try (QwenEngineSpi gated = new GatedEngine(engine, gate, gate.options())) {
            assertThatThrownBy(() -> gated.generate("xin chào", GenParams.defaults()))
                    .isInstanceOfSatisfying(QwenFfmException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCodes.ERR_MEM_GATE));
            assertThat(engine.generateCalls.get()).isZero();
            assertThat(gate.stats().runsDeniedLowMem).isEqualTo(1);
        }
    }

    @Test
    void runSerializesUnderOnePermit() throws Exception {
        FakeEngine engine = new FakeEngine();
        engine.generateSleepMs = 200;
        FakeProbe probe = new FakeProbe();
        MemoryGate gate = MemoryGate.create(fastOptions(), probe); // maxRuns = 1
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (QwenEngineSpi gated = new GatedEngine(engine, gate, gate.options())) {
            gated.loadModel(Path.of("stub:serial"));
            CountDownLatch firstEntered = new CountDownLatch(1);
            Future<String> first = pool.submit(() -> {
                String r = gated.generate("a", GenParams.defaults());
                return r;
            });
            // chờ run 1 chiếm permit rồi mới gửi run 2
            while (gate.stats().runsGranted < 1) {
                Thread.sleep(5);
            }
            long t0 = System.nanoTime();
            Future<String> second = pool.submit(() -> gated.generate("b", GenParams.defaults()));
            String s1 = first.get(5, TimeUnit.SECONDS);
            String s2 = second.get(5, TimeUnit.SECONDS);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            assertThat(s1).isEqualTo("ok:a");
            assertThat(s2).isEqualTo("ok:b");
            // run 2 phải chờ run 1 xong (≥ ~150 ms) — dồn hàng đợi, không đụng ERR_BUSY native
            assertThat(elapsedMs).isGreaterThanOrEqualTo(150);
            assertThat(gate.stats().runsGranted).isEqualTo(2);
            assertThat(gate.stats().runsDeniedLowMem + gate.stats().runsDeniedTimeout).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void runQueueTimesOutWhenBusyTooLong() throws Exception {
        FakeEngine engine = new FakeEngine();
        engine.generateSleepMs = 500;
        FakeProbe probe = new FakeProbe();
        MemoryGate gate = MemoryGate.create(
                MemoryGateOptions.builder().waitTimeoutMs(120).pollIntervalMs(10).build(),
                probe);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (QwenEngineSpi gated = new GatedEngine(engine, gate, gate.options())) {
            gated.loadModel(Path.of("stub:busy"));
            Future<?> first = pool.submit(() -> gated.generate("a", GenParams.defaults()));
            while (gate.stats().runsGranted < 1) {
                Thread.sleep(5);
            }
            assertThatThrownBy(() -> gated.generate("b", GenParams.defaults()))
                    .isInstanceOfSatisfying(QwenFfmException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCodes.ERR_GATE_TIMEOUT));
            first.get(5, TimeUnit.SECONDS);
            assertThat(gate.stats().runsDeniedTimeout).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void runQueuesUntilMemoryFrees() {
        FakeEngine engine = new FakeEngine();
        FakeProbe probe = new FakeProbe();
        probe.lowForFirstReads = 4; // 4 lần đọc đầu: thiếu RAM (bám mốc poll 10 ms)
        probe.lowBytes = 50L << 20;
        probe.bytes = 5L << 30;
        MemoryGate gate = MemoryGate.create(
                MemoryGateOptions.builder().minFreeBytesToRun(192L << 20)
                        .waitTimeoutMs(2_000).pollIntervalMs(10).build(),
                probe);
        try (QwenEngineSpi gated = new GatedEngine(engine, gate, gate.options())) {
            long t0 = System.nanoTime();
            String out = gated.generate("hello", GenParams.defaults());
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(out).isEqualTo("ok:hello");
            // đã chờ RAM nhả (≥ 3 poll ≈ 30 ms) rồi mới chạy
            assertThat(elapsedMs).isGreaterThanOrEqualTo(20);
            assertThat(gate.stats().runsGranted).isEqualTo(1);
        }
    }

    // --------------------------------------------------------------- nạp đè

    @Test
    void reloadWithBiggerModelChecksMemory() {
        FakeEngine engine = new FakeEngine();
        FakeProbe probe = new FakeProbe();
        probe.bytes = 3L << 30;
        MemoryGate gate = MemoryGate.create(
                MemoryGateOptions.builder().modelSizeBytes(1L << 30).autoReserve(false)
                        .reserveBytes(512L << 20).waitTimeoutMs(300).pollIntervalMs(10).build(),
                probe);
        try (QwenEngineSpi gated = new GatedEngine(engine, gate, gate.options())) {
            gated.loadModel(Path.of("stub:m1")); // cần 1 GB + 512 MB ≤ 3 GB → pass
            probe.bytes = 1L << 30; // RAM rơi còn 1 GB
            assertThatThrownBy(() -> gated.loadModel(Path.of("stub:m2")))
                    .isInstanceOfSatisfying(QwenFfmException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCodes.ERR_MEM_GATE));
            // load lần đầu vẫn giữ slot; native chỉ load đúng 1 lần
            assertThat(engine.loadCalls.get()).isEqualTo(1);
        }
    }

    // ----------------------------------------------------------------- khác

    @Test
    void lenientOptionsNeverBlock() {
        FakeEngine engine = new FakeEngine();
        FakeProbe probe = new FakeProbe();
        probe.bytes = 0; // "hết RAM" cũng không chặn — dùng cho CI/disable
        MemoryGate gate = MemoryGate.create(MemoryGateOptions.lenient(), probe);
        try (QwenEngineSpi gated = new GatedEngine(engine, gate, MemoryGateOptions.lenient())) {
            gated.loadModel(Path.of("stub:free"));
            assertThat(gated.generate("x", GenParams.defaults())).isEqualTo("ok:x");
        }
    }

    @Test
    void passthroughMethodsDelegate() {
        FakeEngine engine = new FakeEngine();
        FakeProbe probe = new FakeProbe();
        MemoryGate gate = MemoryGate.create(fastOptions(), probe);
        try (GatedEngine gated = new GatedEngine(engine, gate, gate.options())) {
            assertThat(gated.name()).isEqualTo("fake-engine");
            assertThat(gated.version()).isEqualTo("0.0-test");
            assertThat(gated.abiVersion()).isEqualTo(1);
            assertThat(gated.stats().engine()).isEqualTo("fake");
            gated.loadModel(Path.of("stub:passthrough"));
            assertThat(gated.isLoaded()).isTrue();
            assertThat(gated.gateStats().loadsGranted).isEqualTo(1);
        }
        assertThat(engine.closeCalls.get()).isEqualTo(1);
    }

    @Test
    void errorClassificationHelpers() {
        QwenFfmException mem = new QwenFfmException(ErrorCodes.ERR_MEM_GATE, "thiếu RAM");
        QwenFfmException timeout = new QwenFfmException(ErrorCodes.ERR_GATE_TIMEOUT, "quá hạn");
        QwenFfmException busy = new QwenFfmException(ErrorCodes.ERR_BUSY, "bận");
        assertTrue(mem.isMemoryDenied() && mem.isGateError());
        assertTrue(timeout.isGateTimeout() && timeout.isGateError());
        assertThat(ErrorCodes.name(ErrorCodes.ERR_MEM_GATE)).isEqualTo("ERR_MEM_GATE");
        assertThat(ErrorCodes.name(ErrorCodes.ERR_GATE_TIMEOUT)).isEqualTo("ERR_GATE_TIMEOUT");
        assertThat(busy.isGateError()).isFalse();
    }
}
