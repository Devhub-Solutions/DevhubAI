package vn.io.devhub.qwen.gate;

import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.QwenFfmException;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cầu chì bộ nhớ DUY NHẤT của JVM: mọi engine đi qua {@link GatedEngine} đều
 * phải lấy phép ở đây trước khi chạm xuống native Rust.
 *
 * <p><b>Vì sao cần gate:</b> trên máy 4 GB, model 1.7B chiếm peak ~2,92 GB —
 * nạp 2 model hoặc chạy 2 suy luận song song là tràn RAM ngay (đã xác nhận khi
 * thử 2 model 0.6B song song ở vòng kiểm thử 1). Native chỉ guard 1 run
 * <i>trong một engine</i> (ERR_BUSY); gate guard ở tầng JVM: 1 model nạp,
 * 1 run, và RAM khả dụng phải vượt ngưỡng — kể cả khi call site rải rác khắp
 * dự án, tất cả đều chẩy qua một điểm này.</p>
 *
 * <p><b>Cơ chế:</b></p>
 * <ul>
 *   <li>{@code beginLoad(modelBytes)}: lấy slot model (tối đa
 *       {@code maxLoadedModels}) + kiểm tra {@code MemAvailable >= modelBytes +
 *       reserve}; permit giữ đến khi engine {@code close()}.</li>
 *   <li>{@code beginRun()}: lấy permit run (tối đa {@code maxConcurrentRuns}) +
 *       kiểm tra {@code MemAvailable >= minFreeBytesToRun}; permit trả ngay khi
 *       run kết thúc (try-with-resources).</li>
 *   <li>Không đủ RAM/slot: chờ dò lại đến {@code waitTimeoutMs}, quá hạn →
 *       {@link QwenFfmException} với mã {@link ErrorCodes#ERR_MEM_GATE}
 *       (thiếu RAM) hoặc {@link ErrorCodes#ERR_GATE_TIMEOUT} (chờ lượt quá
 *       hạn) — thông điệp ghi rõ số liệu cần/có để xử lý.</li>
 * </ul>
 *
 * <p>Gate dùng chung JVM lấy từ {@link #shared()}; test tạo instance riêng qua
 * {@link #create(MemoryGateOptions, MemoryProbe)} với probe giả.</p>
 */
public final class MemoryGate {

    private static final MemoryGate[] SHARED_SLOT = new MemoryGate[1];

    private final MemoryProbe probe;
    private final MemoryGateOptions opts;
    private final Semaphore runPermits;
    private final Semaphore modelSlots;

    private final AtomicLong loadsGranted = new AtomicLong();
    private final AtomicLong loadsDeniedLowMem = new AtomicLong();
    private final AtomicLong loadsDeniedTimeout = new AtomicLong();
    private final AtomicLong runsGranted = new AtomicLong();
    private final AtomicLong runsDeniedLowMem = new AtomicLong();
    private final AtomicLong runsDeniedTimeout = new AtomicLong();
    private final AtomicLong totalWaitMs = new AtomicLong();
    private final AtomicLong lastAvailableBytes = new AtomicLong(-1);

    private MemoryGate(MemoryGateOptions opts, MemoryProbe probe) {
        this.opts = opts;
        this.probe = probe;
        this.runPermits = new Semaphore(opts.maxConcurrentRuns());
        this.modelSlots = new Semaphore(opts.maxLoadedModels());
    }

    /**
     * Gate dùng chung toàn JVM. Options lấy từ {@code -Dqwen.gate.*} ở lần dùng
     * đầu tiên; mọi {@link GatedEngine} tạo sau (bất kỳ ở đâu trong dự án) đều
     * chia sẻ cùng slot/permit — đó chính là "một cửa".
     */
    public static MemoryGate shared() {
        MemoryGate g = SHARED_SLOT[0];
        if (g == null) {
            synchronized (MemoryGate.class) {
                g = SHARED_SLOT[0];
                if (g == null) {
                    g = new MemoryGate(MemoryGateOptions.fromSystemProperties(), SystemMemory.instance());
                    SHARED_SLOT[0] = g;
                }
            }
        }
        return g;
    }

    /**
     * Đặt options cho gate dùng chung TRƯỚC khi có engine nào dùng nó
     * (first-write-wins). Spring auto-config gọi ở đây để cấu hình
     * {@code qwen.rust.gate.*} có hiệu lực.
     *
     * @return gate dùng chung hiện hành (nếu đã được cấu hình trước đó thì
     *         options mới bị bỏ qua — trả về gate đang tồn tại).
     */
    public static synchronized MemoryGate configureShared(MemoryGateOptions options) {
        if (SHARED_SLOT[0] == null) {
            SHARED_SLOT[0] = new MemoryGate(options, SystemMemory.instance());
        }
        return SHARED_SLOT[0];
    }

    /**
     * Xoá gate dùng chung để test class tiếp theo cấu hình lại từ đầu.
     *
     * <p><b>Chỉ dành cho test</b> (JVM gộp nhiều module test: các test class chạy
     * chung một surefire JVM nên {@code first-write-wins} của production khiến
     * cấu hình ngưỡng riêng của một test class bị bỏ qua nếu gate đã được init
     * bởi test class khác chạy trước). KHÔNG dùng trong code production —
     * semantic first-write-wins là chủ đích.</p>
     */
    public static synchronized void resetSharedForTesting() {
        SHARED_SLOT[0] = null;
    }

    /** Instance riêng cho test (probe giả) hoặc trường hợp cần gate tách bạch. */
    public static MemoryGate create(MemoryGateOptions options, MemoryProbe probe) {
        return new MemoryGate(options, probe);
    }

    /**
     * Lấy phép nạp model: chờ đến khi có slot model rảnh VÀ RAM khả dụng đủ
     * {@code modelBytes + reserve}. Permit giữ đến khi {@code close()} engine.
     *
     * @throws QwenFfmException {@link ErrorCodes#ERR_MEM_GATE} nếu thiếu RAM,
     *         {@link ErrorCodes#ERR_GATE_TIMEOUT} nếu hết hạn chờ slot.
     */
    public GatePermit beginLoad(long modelBytes) {
        long need = opts.requiredFreeToLoad(modelBytes);
        long startedAt = nowMs();
        long deadline = startedAt + opts.waitTimeoutMs();
        boolean sawSlotBusy = false;
        boolean sawLowMem = false;

        while (true) {
            boolean slotTaken = modelSlots.tryAcquire();
            if (slotTaken) {
                long avail = probe.availableBytes();
                lastAvailableBytes.set(avail);
                if (avail >= need) {
                    loadsGranted.incrementAndGet();
                    totalWaitMs.addAndGet(nowMs() - startedAt);
                    return new GatePermit(modelSlots::release);
                }
                modelSlots.release();
                sawLowMem = true;
            } else {
                sawSlotBusy = true;
            }
            if (nowMs() >= deadline) {
                denyLoad(sawLowMem, sawSlotBusy, need);
            }
            sleepQuietly();
        }
    }

    /**
     * Kiểm tra "chỉ RAM" cho trường hợp nạp đè model khi engine đã giữ slot
     * (nạp model thứ hai to hơn cần đủ dư địa, dù không lấy thêm slot).
     *
     * @throws QwenFfmException {@link ErrorCodes#ERR_MEM_GATE} nếu thiếu RAM.
     */
    public void checkLoadMemory(long modelBytes) {
        long need = opts.requiredFreeToLoad(modelBytes);
        long avail = probe.availableBytes();
        lastAvailableBytes.set(avail);
        if (avail < need) {
            loadsDeniedLowMem.incrementAndGet();
            throw new QwenFfmException(ErrorCodes.ERR_MEM_GATE, String.format(
                    "Không nạp đè model: cần ≥ %s RAM khả dụng (model %s + dư địa %s), hiện có %s. "
                            + "Hãy đóng model/engine khác hoặc tăng qwen.gate.min-free-run-mb.",
                    human(need), human(modelBytes), human(need - modelBytes), human(avail)));
        }
    }

    /**
     * Lấy phép chạy suy luận: chờ đến khi có permit run rảnh VÀ RAM khả dụng ≥
     * {@code minFreeBytesToRun}. Permit trả khi khối try-with-resources đóng.
     *
     * @throws QwenFfmException {@link ErrorCodes#ERR_MEM_GATE} nếu thiếu RAM,
     *         {@link ErrorCodes#ERR_GATE_TIMEOUT} nếu hết hạn chờ lượt.
     */
    public GatePermit beginRun() {
        long startedAt = nowMs();
        long deadline = startedAt + opts.waitTimeoutMs();
        boolean sawBusy = false;
        boolean sawLowMem = false;

        while (true) {
            boolean permitTaken = runPermits.tryAcquire();
            if (permitTaken) {
                long avail = probe.availableBytes();
                lastAvailableBytes.set(avail);
                if (avail >= opts.minFreeBytesToRun()) {
                    runsGranted.incrementAndGet();
                    totalWaitMs.addAndGet(nowMs() - startedAt);
                    return new GatePermit(runPermits::release);
                }
                runPermits.release();
                sawLowMem = true;
            } else {
                sawBusy = true;
            }
            if (nowMs() >= deadline) {
                denyRun(sawLowMem, sawBusy);
            }
            sleepQuietly();
        }
    }

    /** Snapshot chỉ số hiện tại. */
    public GateStats stats() {
        return new GateStats(loadsGranted, loadsDeniedLowMem, loadsDeniedTimeout,
                runsGranted, runsDeniedLowMem, runsDeniedTimeout,
                totalWaitMs, lastAvailableBytes, opts.maxConcurrentRuns(), opts.maxLoadedModels());
    }

    /** Options đang áp dụng (chẩn đoán/log). */
    public MemoryGateOptions options() {
        return opts;
    }

    // ---------------------------------------------------------------- internals

    private void denyLoad(boolean sawLowMem, boolean sawSlotBusy, long need) {
        if (sawLowMem) {
            loadsDeniedLowMem.incrementAndGet();
            long avail = lastAvailableBytes.get();
            throw new QwenFfmException(ErrorCodes.ERR_MEM_GATE, String.format(
                    "Không nạp model: cần ≥ %s RAM khả dụng, hiện có %s. "
                            + "Máy edge 4 GB chỉ đủ 1 model 1.7B (peak ~2,92 GB) — hãy đóng model/engine khác trước. "
                            + "Có thể nới ngưỡng bằng -Dqwen.gate.reserve-mb=<MB>.",
                    human(need), human(Math.max(avail, 0))));
        }
        // chỉ thiếu do slot bị giữ (model khác đang nạp trong JVM này)
        loadsDeniedTimeout.incrementAndGet();
        throw new QwenFfmException(ErrorCodes.ERR_GATE_TIMEOUT, String.format(
                "Quá hạn chờ slot model (%d ms): đã có %d model nạp trong JVM (maxModels=%d). "
                        + "Đóng engine cũ hoặc tăng qwen.gate.max-models nếu máy đủ RAM.",
                opts.waitTimeoutMs(), opts.maxLoadedModels() - modelSlots.availablePermits(), opts.maxLoadedModels()));
    }

    private void denyRun(boolean sawLowMem, boolean sawBusy) {
        if (sawLowMem) {
            runsDeniedLowMem.incrementAndGet();
            long avail = lastAvailableBytes.get();
            throw new QwenFfmException(ErrorCodes.ERR_MEM_GATE, String.format(
                    "Không chạy suy luận: RAM khả dụng %s < ngưỡng %s. "
                            + "KV cache lớn dần trong run — hạ max-tokens/context hoặc đóng ứng dụng chiếm RAM khác.",
                    human(Math.max(avail, 0)), human(opts.minFreeBytesToRun())));
        }
        runsDeniedTimeout.incrementAndGet();
        throw new QwenFfmException(ErrorCodes.ERR_GATE_TIMEOUT, String.format(
                "Quá hạn chờ lượt chạy (%d ms): %d run đang chiếm (maxRuns=%d). "
                        + "Native engine chỉ chạy 1 run/engine; gate dồn mọi call site vào hàng đợi chung — "
                        + "tăng qwen.gate.max-runs nếu chấp nhận hy sinh RAM.",
                opts.waitTimeoutMs(), opts.maxConcurrentRuns() - runPermits.availablePermits(), opts.maxConcurrentRuns()));
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(opts.pollIntervalMs());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new QwenFfmException(ErrorCodes.ERR_GATE_TIMEOUT,
                    "Thread bị gián đoạn trong khi chờ phép qua gate bộ nhớ", e);
        }
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private static String human(long bytes) {
        return MemoryGateOptions.humanBytes(bytes);
    }
}
