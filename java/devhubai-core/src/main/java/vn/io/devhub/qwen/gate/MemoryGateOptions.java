package vn.io.devhub.qwen.gate;

import java.util.Locale;

/**
 * Cấu hình gate bộ nhớ — áp dụng cho MỌI lời {@code loadModel/generate/
 * generateStream} đi qua {@link GatedEngine}, bất kể call site ở đâu
 * (ví dụ, starter Spring, CLI, bench… đều tự động chịu ràng buộc này).
 *
 * <p>Ngưỡng dựng từ số liệu đo thật trên sandbox 4 GB RAM (2 vCPU, AVX-512),
 * xem {@code docs/MEMORY_GATE.md}:</p>
 * <ul>
 *   <li>Qwen3-1.7B-Q4_K_M: file GGUF 1,28 GB → peak RSS 2,92 GB (dư địa cần
 *       ≈ 1,6 GB cho KV cache paged + workspace + JVM);</li>
 *   <li>Qwen3-0.6B-Q4_K_M: file ~0,48 GB → peak RSS ~1,67 GB (dư địa ≈ 1,2 GB).</li>
 * </ul>
 *
 * <p>Chế độ mặc định {@link #defaults()}: reserve tự suy từ kích thước file
 * model (auto), tối đa 1 model nạp và 1 run đồng thời trong toàn JVM — đúng
 * giới hạn máy 4 GB mà không cần dev nào nhớ luật.</p>
 */
public final class MemoryGateOptions {

    private final long modelSizeBytes;      // 0 = tự đo từ file khi loadModel
    private final long reserveBytes;        // dư địa cần ngoài weights (KV/workspace/JVM)
    private final boolean autoReserve;      // true → reserve suy theo modelSizeBytes lúc load
    private final long minFreeBytesToRun;   // RAM khả dụng tối thiểu để bắt đầu 1 run
    private final int maxConcurrentRuns;    // tối đa N run đồng thời toàn JVM
    private final int maxLoadedModels;      // tối đa N model nạp đồng thời toàn JVM
    private final long waitTimeoutMs;       // hạn chờ lớn nhất trước khi từ chối
    private final long pollIntervalMs;      // chu kỳ dò lại khi đang chờ

    private MemoryGateOptions(Builder b) {
        this.modelSizeBytes = b.modelSizeBytes;
        this.reserveBytes = b.reserveBytes;
        this.autoReserve = b.autoReserve;
        this.minFreeBytesToRun = b.minFreeBytesToRun;
        this.maxConcurrentRuns = b.maxConcurrentRuns;
        this.maxLoadedModels = b.maxLoadedModels;
        this.waitTimeoutMs = b.waitTimeoutMs;
        this.pollIntervalMs = b.pollIntervalMs;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Mặc định an toàn cho máy edge 4 GB: auto reserve, 1 model, 1 run. */
    public static MemoryGateOptions defaults() {
        return builder().build();
    }

    /** Preset cho Qwen3-1.7B-Q4_K_M (đo thật: file 1,28 GB, peak RSS 2,92 GB → dư địa ≈ 1,64 GB). */
    public static MemoryGateOptions forQwen3_17B() {
        return builder().reserveBytes(1_600L << 20).autoReserve(false).build();
    }

    /** Preset cho Qwen3-0.6B-Q4_K_M (đo thật: peak ~1,67 GB với context 4096). */
    public static MemoryGateOptions forQwen3_06B() {
        return builder().reserveBytes(1_200L << 20).autoReserve(false).build();
    }

    /**
     * Vô hiệu gate: cho phép mọi lời gọi đi thẳng (dùng cho CI máy mạnh hoặc
     * {@code -Dqwen.gate.enabled=false}).
     */
    public static MemoryGateOptions lenient() {
        return builder()
                .maxConcurrentRuns(Integer.MAX_VALUE)
                .maxLoadedModels(Integer.MAX_VALUE)
                .minFreeBytesToRun(0)
                .reserveBytes(0)
                .autoReserve(false)
                .waitTimeoutMs(0)
                .build();
    }

    /**
     * Đọc cấu hình từ system properties ({@code -Dqwen.gate.*}); thiếu gì dùng
     * mặc định đó:
     * <pre>
     *   qwen.gate.enabled         (mặc định true; false → {@link #lenient()})
     *   qwen.gate.max-runs        (mặc định 1)
     *   qwen.gate.max-models      (mặc định 1)
     *   qwen.gate.reserve-mb      (mặc định -1 = auto theo size model)
     *   qwen.gate.min-free-run-mb (mặc định 192)
     *   qwen.gate.wait-timeout-ms (mặc định 10000)
     *   qwen.gate.model-size-mb   (mặc định 0 = tự đo từ file)
     * </pre>
     */
    public static MemoryGateOptions fromSystemProperties() {
        String enabled = System.getProperty("qwen.gate.enabled");
        if (enabled != null && enabled.trim().equalsIgnoreCase("false")) {
            return lenient();
        }
        Builder b = builder();
        int maxRuns = intProp("qwen.gate.max-runs", -1);
        if (maxRuns > 0) b.maxConcurrentRuns(maxRuns);
        int maxModels = intProp("qwen.gate.max-models", -1);
        if (maxModels > 0) b.maxLoadedModels(maxModels);
        long reserveMb = longProp("qwen.gate.reserve-mb", -1);
        if (reserveMb >= 0) b.reserveBytes(reserveMb << 20).autoReserve(false);
        long minFreeRunMb = longProp("qwen.gate.min-free-run-mb", -1);
        if (minFreeRunMb >= 0) b.minFreeBytesToRun(minFreeRunMb << 20);
        long waitMs = longProp("qwen.gate.wait-timeout-ms", -1);
        if (waitMs >= 0) b.waitTimeoutMs(waitMs);
        long modelSizeMb = longProp("qwen.gate.model-size-mb", -1);
        if (modelSizeMb > 0) b.modelSizeBytes(modelSizeMb << 20);
        return b.build();
    }

    private static int intProp(String key, int dflt) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) return dflt;
        try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return dflt; }
    }

    private static long longProp(String key, long dflt) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) return dflt;
        try { return Long.parseLong(v.trim()); } catch (NumberFormatException e) { return dflt; }
    }

    /** Reserve thực dụng cho model có kích thước {@code modelBytes}: suy theo hai mốc đo thật. */
    public static long autoReserveForSize(long modelBytes) {
        if (modelBytes >= 900L << 20) return 1_600L << 20; // anchor 1.7B: file 1,28 GB → peak RSS 2,92 GB (dư địa ~1,64 GB)
        if (modelBytes >= 300L << 20) return 1_200L << 20; // anchor 0.6B: file 0,48 GB → peak RSS 1,67 GB (dư địa ~1,19 GB)
        return 512L << 20;                                  // model nhỏ/stub: dư địa vừa đủ JVM + KV
    }

    public long modelSizeBytes()      { return modelSizeBytes; }
    public long reserveBytes()        { return reserveBytes; }
    public boolean autoReserve()      { return autoReserve; }
    public long minFreeBytesToRun()   { return minFreeBytesToRun; }
    public int maxConcurrentRuns()    { return maxConcurrentRuns; }
    public int maxLoadedModels()      { return maxLoadedModels; }
    public long waitTimeoutMs()       { return waitTimeoutMs; }
    public long pollIntervalMs()      { return pollIntervalMs; }

    /** Reserve áp dụng cho lần load cụ thể — auto thì suy theo size model. */
    public long effectiveReserveBytes(long modelBytes) {
        return autoReserve ? autoReserveForSize(modelBytes) : reserveBytes;
    }

    /** Tổng RAM khả dụng cần có để nạp model cỡ {@code modelBytes}. */
    public long requiredFreeToLoad(long modelBytes) {
        return modelBytes + effectiveReserveBytes(modelBytes);
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT,
                "MemoryGateOptions{maxRuns=%d, maxModels=%d, reserve=%s, minFreeToRun=%d MB, waitTimeout=%d ms}",
                maxConcurrentRuns, maxLoadedModels,
                autoReserve ? "auto" : humanBytes(reserveBytes),
                minFreeBytesToRun >> 20, waitTimeoutMs);
    }

    static String humanBytes(long b) {
        if (b >= 1L << 30) return String.format(Locale.ROOT, "%.1f GB", b / (double) (1L << 30));
        if (b >= 1L << 20) return (b >> 20) + " MB";
        return b + " B";
    }

    public static final class Builder {
        private long modelSizeBytes = 0;
        private long reserveBytes = 512L << 20;
        private boolean autoReserve = true;
        private long minFreeBytesToRun = 192L << 20;
        private int maxConcurrentRuns = 1;
        private int maxLoadedModels = 1;
        private long waitTimeoutMs = 10_000;
        private long pollIntervalMs = 25;

        /** Kích thước model biết trước (byte); 0 = đo từ file khi loadModel. */
        public Builder modelSizeBytes(long v) { this.modelSizeBytes = v; return this; }
        /** Dư địa bắt buộc ngoài weights — có hiệu lực khi {@code autoReserve(false)}. */
        public Builder reserveBytes(long v) { this.reserveBytes = v; return this; }
        /** Bật/tắt suy reserve tự động theo size model (mặc định bật). */
        public Builder autoReserve(boolean v) { this.autoReserve = v; return this; }
        /** RAM khả dụng tối thiểu để bắt đầu một run (KV cache lớn dần trong run). */
        public Builder minFreeBytesToRun(long v) { this.minFreeBytesToRun = v; return this; }
        /** Số run sinh văn bản tối đa chạy đồng thời trong toàn JVM. */
        public Builder maxConcurrentRuns(int v) { this.maxConcurrentRuns = v; return this; }
        /** Số model nạp đồng thời tối đa trong toàn JVM (mỗi model = ~1–3 GB native). */
        public Builder maxLoadedModels(int v) { this.maxLoadedModels = v; return this; }
        /** Hạn chờ tối đa khi hàng đợi thiếu RAM/slot; quá hạn → lỗi gate. */
        public Builder waitTimeoutMs(long v) { this.waitTimeoutMs = v; return this; }
        /** Chu kỳ dò lại khi đang chờ (mặc định 25 ms). */
        public Builder pollIntervalMs(long v) { this.pollIntervalMs = v; return this; }

        public MemoryGateOptions build() {
            if (maxConcurrentRuns < 1) throw new IllegalArgumentException("maxConcurrentRuns phải >= 1");
            if (maxLoadedModels < 1) throw new IllegalArgumentException("maxLoadedModels phải >= 1");
            if (pollIntervalMs < 1) throw new IllegalArgumentException("pollIntervalMs phải >= 1");
            if (waitTimeoutMs < 0) throw new IllegalArgumentException("waitTimeoutMs không được âm");
            return new MemoryGateOptions(this);
        }
    }
}
