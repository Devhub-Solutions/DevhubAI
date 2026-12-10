package vn.io.devhub.qwen.spring;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cấu hình Spring cho Rust core, prefix {@code qwen.rust}:
 * <pre>
 * qwen.rust.enabled=true
 * qwen.rust.library-path=/opt/qwen/libqwen_rs_core.so
 * qwen.rust.model-path=/opt/models/qwen3-0.6b-q4k.gguf
 * qwen.rust.model-id=qwen3-1.7b-q4km     # hoặc dùng catalog: model tải về cache nếu thiếu
 * qwen.rust.model-dir=/var/cache/devhubai/models
 * qwen.rust.auto-download=false          # true = tải model khi khởi động nếu cache thiếu
 * qwen.rust.n-threads=8
 * qwen.rust.context-len=4096
 * qwen.rust.prefill-batch=512
 * qwen.rust.scheduler=paged
 * qwen.rust.warmup-tokens=4
 * qwen.rust.tokenizer-dir=
 * qwen.rust.enable-thinking=false
 * qwen.rust.isq-kind=
 * qwen.rust.speculative.enabled=false
 * qwen.rust.speculative.draft-path=
 * qwen.rust.speculative.top-k=4
 * qwen.rust.speculative.max-seq=8
 * </pre>
 */
@ConfigurationProperties(prefix = "qwen.rust")
public class QwenRustProperties {

    private boolean enabled = true;
    /** Đường dẫn libqwen_rs_core(.so/.dylib/.dll); trống → QRS_LIB_PATH hoặc loadLibrary. */
    private String libraryPath = "";
    /** Model nạp ngay lúc khởi động; trống → nạp sau bằng loadModel(). */
    private String modelPath = "";
    /**
     * Model theo id của {@code ModelCatalog} — chiến lược "model ngoài package":
     * file GGUF nằm ở thư mục cache ({@code model-dir}), thiếu thì tải đúng một
     * lần khi {@code auto-download=true}; KHÔNG BAO GIỜ tải khi chỉ import
     * thư viện. Khi cả {@code model-path} và {@code model-id} đều đặt thì
     * {@code model-path} thắng (file cục bộ tuỳ ý không qua catalog).
     */
    private String modelId = "";
    /** Thư mục cache model; trống → thứ tự mặc định của ModelRepository (-Dqwen.model.dir → env → ~/.cache). */
    private String modelDir = "";
    /** Cho phép tải model khi khởi động nếu cache thiếu (kèm xác minh checksum). */
    private boolean autoDownload = false;

    private String engine = "auto";
    private int nThreads = 0;
    private int contextLen = 4096;
    private int prefillBatch = 512;
    private String scheduler = "paged";
    private int warmupTokens = 4;
    private String tokenizerDir = "";
    private boolean enableThinking = false;
    private String isqKind = "";

    private final Speculative speculative = new Speculative();

    /** Gate bộ nhớ dùng chung JVM — xử lý chỉ khi đủ RAM, mọi call site tự qua. */
    private final Gate gate = new Gate();

    /** Field lạ (tương lai) merge thẳng vào config JSON — forward compatible. */
    private Map<String, Object> additional = new LinkedHashMap<>();

    public static class Speculative {
        private boolean enabled = false;
        private String draftPath = "";
        private int topK = 4;
        private int maxSeq = 8;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public String getDraftPath() { return draftPath; }
        public void setDraftPath(String v) { this.draftPath = v; }
        public int getTopK() { return topK; }
        public void setTopK(int v) { this.topK = v; }
        public int getMaxSeq() { return maxSeq; }
        public void setMaxSeq(int v) { this.maxSeq = v; }
    }

    /**
     * Cấu hình gate bộ nhớ (prefix {@code qwen.rust.gate}): luật "chỉ xử lý
     * khi đủ bộ nhớ" áp dụng TẬP TRUNG — mọi call site gọi engine bean đều
     * tự chịu, không cần if-check ở từng nơi.
     * <pre>
     * qwen.rust.gate.enabled=true
     * qwen.rust.gate.max-runs=1           # số run đồng thời toàn JVM
     * qwen.rust.gate.max-models=1         # số model nạp đồng thời toàn JVM
     * qwen.rust.gate.reserve-mb=-1        # -1 = tự suy theo size model (mốc đo thật 0.6B/1.7B)
     * qwen.rust.gate.min-free-run-mb=192  # RAM khả dụng tối thiểu để bắt đầu run
     * qwen.rust.gate.wait-timeout-ms=10000
     * qwen.rust.gate.model-size-mb=0      # 0 = tự đo từ file model-path
     * </pre>
     */
    public static class Gate {
        private boolean enabled = true;
        private int maxRuns = 1;
        private int maxModels = 1;
        private long reserveMb = -1;
        private long minFreeRunMb = 192;
        private long waitTimeoutMs = 10_000;
        private long modelSizeMb = 0;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public int getMaxRuns() { return maxRuns; }
        public void setMaxRuns(int v) { this.maxRuns = v; }
        public int getMaxModels() { return maxModels; }
        public void setMaxModels(int v) { this.maxModels = v; }
        public long getReserveMb() { return reserveMb; }
        public void setReserveMb(long v) { this.reserveMb = v; }
        public long getMinFreeRunMb() { return minFreeRunMb; }
        public void setMinFreeRunMb(long v) { this.minFreeRunMb = v; }
        public long getWaitTimeoutMs() { return waitTimeoutMs; }
        public void setWaitTimeoutMs(long v) { this.waitTimeoutMs = v; }
        public long getModelSizeMb() { return modelSizeMb; }
        public void setModelSizeMb(long v) { this.modelSizeMb = v; }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean v) { this.enabled = v; }
    public String getLibraryPath() { return libraryPath; }
    public void setLibraryPath(String v) { this.libraryPath = v; }
    public String getModelPath() { return modelPath; }
    public void setModelPath(String v) { this.modelPath = v; }
    public String getModelId() { return modelId; }
    public void setModelId(String v) { this.modelId = v; }
    public String getModelDir() { return modelDir; }
    public void setModelDir(String v) { this.modelDir = v; }
    public boolean isAutoDownload() { return autoDownload; }
    public void setAutoDownload(boolean v) { this.autoDownload = v; }
    public String getEngine() { return engine; }
    public void setEngine(String v) { this.engine = v; }
    public int getNThreads() { return nThreads; }
    public void setNThreads(int v) { this.nThreads = v; }
    public int getContextLen() { return contextLen; }
    public void setContextLen(int v) { this.contextLen = v; }
    public int getPrefillBatch() { return prefillBatch; }
    public void setPrefillBatch(int v) { this.prefillBatch = v; }
    public String getScheduler() { return scheduler; }
    public void setScheduler(String v) { this.scheduler = v; }
    public int getWarmupTokens() { return warmupTokens; }
    public void setWarmupTokens(int v) { this.warmupTokens = v; }
    public String getTokenizerDir() { return tokenizerDir; }
    public void setTokenizerDir(String v) { this.tokenizerDir = v; }
    public boolean isEnableThinking() { return enableThinking; }
    public void setEnableThinking(boolean v) { this.enableThinking = v; }
    public String getIsqKind() { return isqKind; }
    public void setIsqKind(String v) { this.isqKind = v; }
    public Speculative getSpeculative() { return speculative; }
    public Gate getGate() { return gate; }
    public Map<String, Object> getAdditional() { return additional; }
    public void setAdditional(Map<String, Object> v) { this.additional = v; }
}
