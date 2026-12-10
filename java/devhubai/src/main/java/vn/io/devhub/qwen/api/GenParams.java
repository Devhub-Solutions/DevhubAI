package vn.io.devhub.qwen.api;

import vn.io.devhub.qwen.rust.Jsons;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Tham số cho từng lần sinh văn bản — khớp {@code GenParams} phía Rust.
 * seed = 0: engine tự dẫn xuất từ hash(prompt) (reference engine) hoặc sampling
 * ngẫu nhiên; seed != 0: reference engine dùng đúng seed, mistralrs chuyển sang
 * sampler greedy xác định (SDK 0.8.1 không nhận seed trực tiếp).
 */
public final class GenParams {
    private final int maxTokens;
    private final double temperature;
    private final double topP;
    private final int topK;
    private final long seed;
    private final boolean echoPrompt;
    private final List<String> stop;

    private GenParams(Builder b) {
        this.maxTokens = b.maxTokens;
        this.temperature = b.temperature;
        this.topP = b.topP;
        this.topK = b.topK;
        this.seed = b.seed;
        this.echoPrompt = b.echoPrompt;
        this.stop = Collections.unmodifiableList(new ArrayList<>(b.stop));
    }

    public static Builder builder() {
        return new Builder();
    }

    public static GenParams defaults() {
        return builder().build();
    }

    public int maxTokens() { return maxTokens; }
    public double temperature() { return temperature; }
    public double topP() { return topP; }
    public int topK() { return topK; }
    public long seed() { return seed; }
    public boolean echoPrompt() { return echoPrompt; }
    public List<String> stop() { return stop; }

    public String toJson() {
        StringBuilder sb = new StringBuilder(128);
        sb.append('{');
        Jsons.num(sb, "max_tokens", maxTokens).append(',');
        Jsons.num(sb, "temperature", temperature).append(',');
        Jsons.num(sb, "top_p", topP).append(',');
        Jsons.num(sb, "top_k", topK).append(',');
        Jsons.num(sb, "seed", seed).append(',');
        Jsons.bool(sb, "echo_prompt", echoPrompt).append(',');
        sb.append("\"stop\":[");
        for (int i = 0; i < stop.size(); i++) {
            if (i > 0) sb.append(',');
            Jsons.str(sb, stop.get(i));
        }
        sb.append(']');
        sb.append('}');
        return sb.toString();
    }

    public static final class Builder {
        private int maxTokens = 256;
        private double temperature = 0.7;
        private double topP = 0.95;
        private int topK = 40;
        private long seed = 0;
        private boolean echoPrompt = false;
        private List<String> stop = new ArrayList<>();

        public Builder maxTokens(int v) {
            if (v < 1 || v > 32768) throw new IllegalArgumentException("max_tokens phải trong [1, 32768]: " + v);
            this.maxTokens = v;
            return this;
        }

        public Builder temperature(double v) {
            if (v < 0 || v > 2.0) throw new IllegalArgumentException("temperature phải trong [0, 2.0]: " + v);
            this.temperature = v;
            return this;
        }

        public Builder topP(double v) {
            if (v <= 0 || v > 1.0) throw new IllegalArgumentException("top_p phải trong (0, 1]: " + v);
            this.topP = v;
            return this;
        }

        public Builder topK(int v) {
            if (v < 1 || v > 256) throw new IllegalArgumentException("top_k phải trong [1, 256]: " + v);
            this.topK = v;
            return this;
        }

        public Builder seed(long v) {
            this.seed = v;
            return this;
        }

        public Builder echoPrompt(boolean v) {
            this.echoPrompt = v;
            return this;
        }

        public Builder stop(List<String> v) {
            Objects.requireNonNull(v, "stop");
            this.stop = new ArrayList<>(v);
            return this;
        }

        public Builder addStop(String token) {
            Objects.requireNonNull(token, "stop token");
            this.stop.add(token);
            return this;
        }

        public GenParams build() {
            return new GenParams(this);
        }
    }
}
