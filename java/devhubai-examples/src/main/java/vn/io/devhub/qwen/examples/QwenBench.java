package vn.io.devhub.qwen.examples;

import vn.io.devhub.qwen.api.GenParams;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.rust.QwenRustCore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Benchmark TTFT / tok/s end-to-end từ phía Java (qua FFM).
 *
 * <pre>
 * java ... vn.io.devhub.qwen.examples.QwenBench \
 *   --lib ... --model qwen3-0.6b-q4k.gguf \
 *   --prompts bench/prompts.txt --runs 3 --max-tokens 128 \
 *   --csv bench/results/bench.csv
 * </pre>
 *
 * Không có --model thật vẫn chạy được với engine reference (sim timings) để
 * kiểm chứng harness — kết quả ghi nhãn engine=reference, KHÔNG dùng cho báo cáo.
 *
 * <p>Đơn vị thống nhất (khuyến nghị sau đợt kiểm thử 0.6B): số token lấy từ
 * <b>engine</b> (cột output_tokens của stats) thay vì đếm từ theo khoảng trắng;
 * tok/s tính theo token engine trên thời gian đồng hồ tường (end-to-end) và
 * thêm cột decode tok/s loại trừ TTFT. Kèm đo bộ nhớ runtime của tiến trình
 * (VmRSS/VmHWM từ /proc/self/status trên Linux, graceful khi không có).</p>
 */
public final class QwenBench {

    record Row(String engine, String model, String promptId, long promptTokens, long outputTokens,
               double ttftMs, double totalMs, double tokPerSec, double decodeTokPerSec,
               long rssKb, long peakKb, boolean cancelled, String note) {}

    public static void main(String[] args) throws Exception {
        String lib = opt(args, "--lib", System.getenv("QRS_LIB_PATH"));
        String model = opt(args, "--model", "stub:bench");
        String engineType = opt(args, "--engine", model.endsWith(".gguf") ? "auto" : "reference");
        Path prompts = Path.of(opt(args, "--prompts", "bench/prompts.txt"));
        int runs = Integer.parseInt(opt(args, "--runs", "3"));
        int maxTokens = Integer.parseInt(opt(args, "--max-tokens", "128"));
        int warmup = Integer.parseInt(opt(args, "--warmup-runs", "1"));
        String csv = opt(args, "--csv", "bench/results/bench.csv");

        QwenRustCore core = QwenRustCore.load(Path.of(lib));
        System.out.println("version: " + core.version());
        System.out.println("isa    : " + QwenCli.describeIsa(core.detectIsa()));

        List<Row> rows = new ArrayList<>();
        try (QwenEngineSpi raw = new vn.io.devhub.qwen.rust.QwenRustEngine(core,
                RustConfig.builder().engine(engineType).build());
             QwenEngineSpi qwen = vn.io.devhub.qwen.gate.QwenEngines.gated(raw)) {
            qwen.loadModel(Path.of(model));
            List<String> lines = Files.readAllLines(prompts, StandardCharsets.UTF_8).stream()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty() && !s.startsWith("#"))
                    .toList();
            System.out.printf(Locale.ROOT, "prompts=%d runs=%d warmup=%d maxTokens=%d%n",
                    lines.size(), runs, warmup, maxTokens);

            for (int r = 0; r < warmup; r++) {
                qwen.generate(lines.get(0), GenParams.builder().maxTokens(16).build());
            }

            int id = 0;
            for (String prompt : lines) {
                for (int r = 0; r < runs; r++) {
                    EngineStats before = qwen.stats();
                    GenParams params = GenParams.builder().maxTokens(maxTokens).seed(r + 1).build();
                    long t0 = System.nanoTime();
                    String text = qwen.generate(prompt, params);
                    long t1 = System.nanoTime();
                    var stats = qwen.stats();
                    // Đơn vị token thống nhất: delta bộ đếm output_tokens của engine
                    // (chính xác từng token, không đếm từ theo khoảng trắng).
                    long outTokens = Math.max(0, stats.outputTokens() - before.outputTokens());
                    long promptTokens = Math.max(0, stats.promptTokens() - before.promptTokens());
                    double wallMs = (t1 - t0) / 1e6;
                    double ttftMs = stats.lastTtftMs(); // số run này (engine ghi ngay trước STATS)
                    double decodeMs = Math.max(0.001, wallMs - ttftMs);
                    double tokPerSec = outTokens / (wallMs / 1000.0);
                    double decodeTokPerSec = outTokens / (decodeMs / 1000.0);
                    long rssKb = memVm("VmRSS");
                    long peakKb = memVm("VmHWM");
                    rows.add(new Row(stats.engine(), model, "p" + id + "_r" + r,
                            promptTokens, outTokens,
                            ttftMs, wallMs, tokPerSec, decodeTokPerSec,
                            rssKb, peakKb, false, ""));
                }
                id++;
            }
        }

        writeCsv(Path.of(csv), rows);
        printSummary(rows);
    }

    /** Bộ nhớ runtime tiến trình hiện tại từ /proc/self/status (kB); Linux-only, thiếu → -1. */
    static long memVm(String field) {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"), StandardCharsets.UTF_8)) {
                if (line.startsWith(field + ":")) {
                    String[] parts = line.trim().split("\\s+");
                    return Long.parseLong(parts[1]);
                }
            }
        } catch (Exception ignored) {
            // nền tảng không phải Linux hoặc không đọc được — trả -1, không cản trở bench
        }
        return -1;
    }

    static void writeCsv(Path path, List<Row> rows) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("engine,model,prompt_id,prompt_tokens,output_tokens,ttft_ms,total_ms,"
                + "tok_per_s,decode_tok_per_s,rss_kb,peak_kb,cancelled,note\n");
        for (Row r : rows) {
            sb.append(String.format(Locale.ROOT,
                    "%s,%s,%s,%d,%d,%.3f,%.3f,%.3f,%.3f,%d,%d,%b,%s%n",
                    r.engine(), r.model(), r.promptId(), r.promptTokens(), r.outputTokens(),
                    r.ttftMs(), r.totalMs(), r.tokPerSec(), r.decodeTokPerSec(),
                    r.rssKb(), r.peakKb(), r.cancelled(), r.note()));
        }
        Files.writeString(path, sb.toString());
        System.out.println("CSV    -> " + path.toAbsolutePath());
    }

    static void printSummary(List<Row> rows) {
        System.out.println("---- SUMMARY (mean) ----");
        rows.stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        r -> r.engine() + "|" + r.promptId().substring(0, r.promptId().indexOf('_'))))
                .forEach((key, list) -> {
                    double ttft = list.stream().mapToDouble(Row::ttftMs).average().orElse(0);
                    double tok = list.stream().mapToDouble(Row::tokPerSec).average().orElse(0);
                    double dec = list.stream().mapToDouble(Row::decodeTokPerSec).average().orElse(0);
                    System.out.printf(Locale.ROOT,
                            "%-8s TTFT=%.1fms tok/s=%.1f decode=%.1f (n=%d)%n",
                            key, ttft, tok, dec, list.size());
                });
        long peakMax = rows.stream().mapToLong(Row::peakKb).max().orElse(-1);
        long rssMax = rows.stream().mapToLong(Row::rssKb).max().orElse(-1);
        if (peakMax > 0) {
            System.out.printf(Locale.ROOT,
                    "MEMORY  rss_max=%,d kB peak_hwm=%,d kB (tiến trình JVM, gồm model native)%n",
                    rssMax, peakMax);
        } else {
            System.out.println("MEMORY  (không đọc được /proc/self/status — bỏ qua)");
        }
    }

    static boolean has(String[] args, String flag) {
        for (String a : args) {
            if (flag.equals(a)) return true;
        }
        return false;
    }

    static String opt(String[] args, String key, String fallback) {
        for (int i = 0; i < args.length - 1; i++) {
            if (key.equals(args[i])) return args[i + 1];
        }
        return fallback;
    }
}
