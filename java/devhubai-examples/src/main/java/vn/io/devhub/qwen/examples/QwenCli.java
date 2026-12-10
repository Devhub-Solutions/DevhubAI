package vn.io.devhub.qwen.examples;

import vn.io.devhub.qwen.api.GenParams;

import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.rust.QwenRustCore;

import java.nio.file.Path;
import java.util.Locale;

/**
 * CLI demo "Java hưởng trọn":
 * <pre>
 * java -cp ... vn.io.devhub.qwen.examples.QwenCli \
 *   --lib target/release/libqwen_rs_core.so \
 *   --model stub:demo \
 *   --engine reference \
 *   --stream --max-tokens 16 \
 *   --prompt "Kiến trúc Java FFM với Rust core"
 * </pre>
 */
public final class QwenCli {

    public static void main(String[] args) throws Exception {
        String lib = opt(args, "--lib", System.getenv("QRS_LIB_PATH"));
        String model = opt(args, "--model", "stub:cli");
        String engine = opt(args, "--engine", "reference");
        String prompt = opt(args, "--prompt", "Xin chào Qwen3 qua Rust core!");
        int maxTokens = Integer.parseInt(opt(args, "--max-tokens", "16"));
        boolean stream = has(args, "--stream");
        String stopFlag = opt(args, "--stop", null); // chuỗi dừng dùng thử (khuyến nghị stop_sequences)

        // Không --lib/QRS_LIB_PATH: loader tự tìm bundled classpath hoặc tự tải
        // natives jar từ Maven Central (NativeLibLoader) — "tải về dùng được".
        QwenRustCore core = (lib == null || lib.isBlank())
                ? QwenRustCore.loadDefault()
                : QwenRustCore.load(Path.of(lib));
        System.out.println("library : " + core.libraryDescription());
        System.out.println("version : " + core.version());
        System.out.printf(Locale.ROOT, "isa     : %s (mask=%d)%n", describeIsa(core.detectIsa()), core.detectIsa());

        boolean gateOn = !has(args, "--no-gate");
        try (QwenEngineSpi raw = new vn.io.devhub.qwen.rust.QwenRustEngine(core,
                RustConfig.builder().engine(engine).sim(25, 6, 64).build());
             QwenEngineSpi qwen = gateOn ? vn.io.devhub.qwen.gate.QwenEngines.gated(raw)
                    : raw) {
            if (gateOn) {
                System.out.println("gate    : " + vn.io.devhub.qwen.gate.MemoryGate.shared().options());
            } else {
                System.out.println("gate    : OFF (--no-gate)");
            }
            qwen.loadModel(Path.of(model));
            GenParams.Builder pb = GenParams.builder().maxTokens(maxTokens).seed(42);
            if (stopFlag != null) {
                pb.addStop(stopFlag);
                System.out.println("stop    : \"" + stopFlag + "\"");
            }
            GenParams params = pb.build();

            if (stream) {
                long t0 = System.nanoTime();
                var session = qwen.generateStream(prompt, params, token -> {
                    System.out.print(token);
                    System.out.flush();
                    return true;
                });
                long t1 = System.nanoTime();
                System.out.println();
                System.out.printf(Locale.ROOT,
                        "[stream] %s | TTFT=%.1fms | %.1f tok/s | cancelled=%s%n",
                        session.text(),
                        session.stats() == null ? 0 : session.stats().lastTtftMs(),
                        session.stats() == null ? 0 : session.stats().avgTokPerSec(),
                        session.cancelled());
                System.out.printf(Locale.ROOT, "[wall]   %.1fms%n", (t1 - t0) / 1e6);
            } else {
                long t0 = System.nanoTime();
                String text = qwen.generate(prompt, params);
                long t1 = System.nanoTime();
                System.out.println("output  : " + text);
                System.out.printf(Locale.ROOT, "[wall]   %.1fms%n", (t1 - t0) / 1e6);
            }
            System.out.println("stats   : " + qwen.stats().summary());
            if (qwen instanceof vn.io.devhub.qwen.gate.GatedEngine g) {
                System.out.println("gateStats: " + g.gateStats().summary());
            }
        }
    }

    static String describeIsa(int mask) {
        if ((mask & 0x4) != 0) {
            String s = "AVX-512";
            if ((mask & 0x8) != 0) s += "+VNNI";
            if ((mask & 0x10) != 0) s += "+BF16";
            return s;
        }
        if ((mask & 0x2) != 0) return "AVX2";
        if ((mask & 0x20) != 0) return "NEON";
        return "SCALAR";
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
