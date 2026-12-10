package vn.io.devhub.qwen.api;

import vn.io.devhub.qwen.rust.JsonUtil;

import java.util.Locale;

/**
 * Snapshot thống kê JSON của engine (bảng phẳng, tương thích cả reference lẫn
 * mistralrs engine). Field có thể mở rộng — parse theo nhu cầu.
 */
public record EngineStats(
        String engine,
        boolean modelLoaded,
        String modelPath,
        long handle,
        int abiVersion,
        long runs,
        long promptTokens,
        long outputTokens,
        long lastTtftUs,
        long lastTotalUs,
        double lastTokPerSec,
        double avgTokPerSec,
        long cancelledRuns,
        long warmups,
        String isa,
        int registryActive
) {
    public static EngineStats parse(String json) {
        return new EngineStats(
                JsonUtil.getString(json, "engine", "unknown"),
                JsonUtil.getBool(json, "model_loaded", false),
                JsonUtil.getString(json, "model_path", null),
                JsonUtil.getLong(json, "handle", 0),
                (int) JsonUtil.getLong(json, "abi_version", 0),
                JsonUtil.getLong(json, "runs", 0),
                JsonUtil.getLong(json, "prompt_tokens", 0),
                JsonUtil.getLong(json, "output_tokens", 0),
                JsonUtil.getLong(json, "last_ttft_us", 0),
                JsonUtil.getLong(json, "last_total_us", 0),
                JsonUtil.getDouble(json, "last_tok_per_s", 0),
                JsonUtil.getDouble(json, "avg_tok_per_s", 0),
                JsonUtil.getLong(json, "cancelled_runs", 0),
                JsonUtil.getLong(json, "warmups", 0),
                JsonUtil.getString(json, "isa", ""),
                (int) JsonUtil.getLong(json, "registry_active", 0)
        );
    }

    /** TTFT (ms) của run cuối — chỉ số chính cho kịch bản edge theo báo cáo. */
    public double lastTtftMs() {
        return lastTtftUs / 1000.0;
    }

    public String summary() {
        return String.format(Locale.ROOT,
                "engine=%s model=%s runs=%d out=%d tok TTFT=%.1fms tok/s=%.1f isa=%s",
                engine, modelLoaded ? "loaded" : "none", runs, outputTokens,
                lastTtftMs(), avgTokPerSec, isa);
    }
}
