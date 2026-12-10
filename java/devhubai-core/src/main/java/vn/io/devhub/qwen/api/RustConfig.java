package vn.io.devhub.qwen.api;

import vn.io.devhub.qwen.rust.Jsons;

/**
 * Cấu hình tạo engine — khớp {@code EngineConfig} phía Rust. Mọi field đều có
 * default trùng phía Rust; JSON được sinh đầy đủ để hành vi xác định.
 */
public final class RustConfig {
    private final String engine;
    private final int nThreads;
    private final int contextLen;
    private final int prefillBatch;
    private final String scheduler;
    private final int warmupTokens;
    private final boolean speculativeEnabled;
    private final String speculativeDraftPath;
    private final int speculativeTopK;
    private final int speculativeMaxSeq;
    private final String isqKind;
    private final int isaOverride;
    private final String tokenizerDir;
    private final boolean enableThinking;
    private final long simTtftMs;
    private final long simTokenDelayMs;
    private final int simTokensPerRun;

    private RustConfig(Builder b) {
        this.engine = b.engine;
        this.nThreads = b.nThreads;
        this.contextLen = b.contextLen;
        this.prefillBatch = b.prefillBatch;
        this.scheduler = b.scheduler;
        this.warmupTokens = b.warmupTokens;
        this.speculativeEnabled = b.speculativeEnabled;
        this.speculativeDraftPath = b.speculativeDraftPath;
        this.speculativeTopK = b.speculativeTopK;
        this.speculativeMaxSeq = b.speculativeMaxSeq;
        this.isqKind = b.isqKind;
        this.isaOverride = b.isaOverride;
        this.tokenizerDir = b.tokenizerDir;
        this.enableThinking = b.enableThinking;
        this.simTtftMs = b.simTtftMs;
        this.simTokenDelayMs = b.simTokenDelayMs;
        this.simTokensPerRun = b.simTokensPerRun;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static RustConfig defaults() {
        return builder().build();
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(384);
        sb.append('{');
        Jsons.str(sb, "engine", engine).append(',');
        Jsons.num(sb, "n_threads", nThreads).append(',');
        Jsons.num(sb, "context_len", contextLen).append(',');
        Jsons.num(sb, "prefill_batch", prefillBatch).append(',');
        Jsons.str(sb, "scheduler", scheduler).append(',');
        Jsons.num(sb, "warmup_tokens", warmupTokens).append(',');
        sb.append("\"speculative\":{");
        Jsons.bool(sb, "enabled", speculativeEnabled).append(',');
        Jsons.str(sb, "draft_path", speculativeDraftPath).append(',');
        Jsons.num(sb, "top_k", speculativeTopK).append(',');
        Jsons.num(sb, "max_seq", speculativeMaxSeq);
        sb.append("},");
        sb.append("\"isq\":{\"kind\":");
        Jsons.str(sb, isqKind);
        sb.append("},");
        Jsons.num(sb, "isa_override", isaOverride).append(',');
        Jsons.str(sb, "tokenizer_dir", tokenizerDir).append(',');
        Jsons.bool(sb, "enable_thinking", enableThinking).append(',');
        sb.append("\"sim\":{");
        Jsons.num(sb, "ttft_ms", simTtftMs).append(',');
        Jsons.num(sb, "token_delay_ms", simTokenDelayMs).append(',');
        Jsons.num(sb, "tokens_per_run", simTokensPerRun);
        sb.append('}');
        sb.append('}');
        return sb.toString();
    }

    public static final class Builder {
        private String engine = "auto";
        private int nThreads = 0;
        private int contextLen = 4096;
        private int prefillBatch = 512;
        private String scheduler = "paged";
        private int warmupTokens = 4;
        private boolean speculativeEnabled = false;
        private String speculativeDraftPath = "";
        private int speculativeTopK = 4;
        private int speculativeMaxSeq = 8;
        private String isqKind = "";
        private int isaOverride = 0;
        private String tokenizerDir = "";
        private boolean enableThinking = false;
        private long simTtftMs = 20;
        private long simTokenDelayMs = 2;
        private int simTokensPerRun = 24;

        public Builder engine(String v) { this.engine = v; return this; }
        public Builder nThreads(int v) { this.nThreads = v; return this; }
        public Builder contextLen(int v) { this.contextLen = v; return this; }
        public Builder prefillBatch(int v) { this.prefillBatch = v; return this; }
        public Builder scheduler(String v) { this.scheduler = v; return this; }
        public Builder warmupTokens(int v) { this.warmupTokens = v; return this; }
        public Builder isqKind(String v) { this.isqKind = v; return this; }
        public Builder isaOverride(int v) { this.isaOverride = v; return this; }
        public Builder tokenizerDir(String v) { this.tokenizerDir = v; return this; }
        public Builder enableThinking(boolean v) { this.enableThinking = v; return this; }

        public Builder speculative(boolean enabled, String draftPath) {
            this.speculativeEnabled = enabled;
            this.speculativeDraftPath = draftPath == null ? "" : draftPath;
            return this;
        }

        public Builder speculativeTopK(int v) { this.speculativeTopK = v; return this; }
        public Builder speculativeMaxSeq(int v) { this.speculativeMaxSeq = v; return this; }

        /** Tham số mô phỏng — chỉ engine reference dùng. */
        public Builder sim(long ttftMs, long tokenDelayMs, int tokensPerRun) {
            this.simTtftMs = ttftMs;
            this.simTokenDelayMs = tokenDelayMs;
            this.simTokensPerRun = tokensPerRun;
            return this;
        }

        /** Cấu hình nhanh cho CI/test: engine reference không trễ. */
        public Builder forTesting() {
            engine("reference").sim(0, 0, 24);
            return this;
        }

        public RustConfig build() {
            return new RustConfig(this);
        }
    }
}
