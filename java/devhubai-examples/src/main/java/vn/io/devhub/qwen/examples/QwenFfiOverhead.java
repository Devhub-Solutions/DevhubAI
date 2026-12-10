package vn.io.devhub.qwen.examples;

import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.rust.QwenRustCore;
import vn.io.devhub.qwen.rust.QwenRustEngine;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Đo FFI overhead:
 * 1) qrs_noop — chi phí thuần của một downcall FFM (ns/lời gọi)
 * 2) generate round-trip JSON với engine reference không trễ — overhead trọn
 *    vòng Java→Rust→JSON→Java (µs/lời gọi)
 *
 * Kết quả này cho biết "thuế" cố định của kiến trúc FFM→Rust so với Java native.
 */
public final class QwenFfiOverhead {

    public static void main(String[] args) throws Exception {
        String lib = opt(args, "--lib", System.getenv("QRS_LIB_PATH"));
        int iterations = Integer.parseInt(opt(args, "--iterations", "5000000"));

        QwenRustCore core = QwenRustCore.load(Path.of(lib));

        // Warmup JIT + linker
        for (int i = 0; i < 200_000; i++) {
            core.noop(i);
        }

        long t0 = System.nanoTime();
        int acc = 0;
        for (int i = 0; i < iterations; i++) {
            acc += core.noop(i);
        }
        long t1 = System.nanoTime();
        double nsPerCall = (t1 - t0) / (double) iterations;
        System.out.printf(Locale.ROOT, "qrs_noop            : %.1f ns/call (%d calls, sink=%d)%n",
                nsPerCall, iterations, acc & 1);

        // Round-trip generate với reference engine không delay
        try (QwenRustEngine engine = new QwenRustEngine(core,
                RustConfig.builder().engine("reference").sim(0, 0, 2).build())) {
            engine.loadModel(java.nio.file.Path.of("stub:overhead"));
            GenParams params = GenParams.builder().maxTokens(2).seed(1).build();
            for (int i = 0; i < 2_000; i++) {
                engine.generate("warmup " + i, params);
            }
            int n = Math.max(2000, Math.min(50_000, iterations / 100));
            long g0 = System.nanoTime();
            for (int i = 0; i < n; i++) {
                engine.generate("round trip " + i, params);
            }
            long g1 = System.nanoTime();
            System.out.printf(Locale.ROOT, "generate round-trip : %.2f µs/call (n=%d, 2 tokens reference, 0 delay)%n",
                    (g1 - g0) / (double) n / 1000.0, n);
            System.out.printf(Locale.ROOT, "context             : version=%s, isa=%s%n",
                    core.version(), QwenCli.describeIsa(core.detectIsa()));
        }
    }

    static String opt(String[] args, String key, String fallback) {
        for (int i = 0; i < args.length - 1; i++) {
            if (key.equals(args[i])) return args[i + 1];
        }
        return fallback;
    }
}
