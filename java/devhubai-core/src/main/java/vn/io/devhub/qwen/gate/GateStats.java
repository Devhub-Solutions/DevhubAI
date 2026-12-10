package vn.io.devhub.qwen.gate;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Snapshot chỉ số của gate tại một thời điểm — để logging, health indicator
 * và chẩn đoán "vì sao lời gọi bị từ chối". Đối tượng bất biến: các giá trị
 * là tổng cộng dồn từ lúc JVM khởi động (hoặc từ lúc tạo {@link MemoryGate}).
 */
public final class GateStats {

    public final long loadsGranted;
    public final long loadsDeniedLowMem;
    public final long loadsDeniedTimeout;
    public final long runsGranted;
    public final long runsDeniedLowMem;
    public final long runsDeniedTimeout;
    public final long totalWaitMs;
    public final long lastAvailableBytes;
    public final int maxRuns;
    public final int maxModels;

    GateStats(AtomicLong loadsGranted, AtomicLong loadsDeniedLowMem, AtomicLong loadsDeniedTimeout,
              AtomicLong runsGranted, AtomicLong runsDeniedLowMem, AtomicLong runsDeniedTimeout,
              AtomicLong totalWaitMs, AtomicLong lastAvailableBytes, int maxRuns, int maxModels) {
        this.loadsGranted = loadsGranted.get();
        this.loadsDeniedLowMem = loadsDeniedLowMem.get();
        this.loadsDeniedTimeout = loadsDeniedTimeout.get();
        this.runsGranted = runsGranted.get();
        this.runsDeniedLowMem = runsDeniedLowMem.get();
        this.runsDeniedTimeout = runsDeniedTimeout.get();
        this.totalWaitMs = totalWaitMs.get();
        this.lastAvailableBytes = lastAvailableBytes.get();
        this.maxRuns = maxRuns;
        this.maxModels = maxModels;
    }

    /** Tổng số lời gọi bị từ chối bởi gate (load + run). */
    public long totalDenied() {
        return loadsDeniedLowMem + loadsDeniedTimeout + runsDeniedLowMem + runsDeniedTimeout;
    }

    /** Dòng tóm tắt một dòng, tiện in log. */
    public String summary() {
        return String.format(Locale.ROOT,
                "gate: load ok=%d deny=%d/%d | run ok=%d deny=%d/%d | wait tổng=%d ms | RAM khả dụng=%d MB | maxRuns=%d maxModels=%d",
                loadsGranted, loadsDeniedLowMem, loadsDeniedTimeout,
                runsGranted, runsDeniedLowMem, runsDeniedTimeout,
                totalWaitMs, lastAvailableBytes >> 20, maxRuns, maxModels);
    }

    @Override
    public String toString() {
        return summary();
    }
}
