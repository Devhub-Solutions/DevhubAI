package vn.io.devhub.qwen.examples;

import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.model.DownloadProgress;
import vn.io.devhub.qwen.model.ModelCatalog;
import vn.io.devhub.qwen.model.ModelManager;
import vn.io.devhub.qwen.model.ModelSpec;
import vn.io.devhub.qwen.model.ModelStatus;
import vn.io.devhub.qwen.model.QwenRuntime;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * CLI quản lý vòng đời model — demo mọi thao tác tải/chuyển/dọn dẹp mà SDK
 * cung cấp, đúng kịch bản "thư viện SDK đưa lên Maven": model KHÔNG nằm trong
 * package, tải đúng một lần vào thư mục cache, lần sau nạp từ đĩa.
 *
 * <p>Các lệnh KHÔNG cần thư viện native (chỉ đụng đĩa/mạng):</p>
 * <pre>
 *   java ModelCli list                    # catalog + trạng thái + dung lượng
 *   java ModelCli download --id qwen3-1.7b-q4km [--force]
 *   java ModelCli verify   --id qwen3-1.7b-q4km
 *   java ModelCli delete   --id qwen3-1.7b-q4km
 *   java ModelCli delete-all
 * </pre>
 *
 * <p>Các lệnh CẦN libqwen_rs_core.so (nạp engine qua gate bộ nhớ):</p>
 * <pre>
 *   java ModelCli run --id qwen3-1.7b-q4km --lib libqwen_rs_core.so \
 *        --engine mistralrs --stream --max-tokens 64 --prompt "Xin chào"
 *   java ModelCli use-local --path /models/Qwen3-1.7B-Q4_K_M.gguf --lib ... --prompt "..."
 * </pre>
 *
 * <p>Chọn thư mục cache: {@code -Dqwen.model.dir=...} hoặc env
 * {@code QWEN_MODEL_DIR} (mặc định {@code ~/.cache/devhubai/models}).</p>
 */
public final class ModelCli {

    public static void main(String[] args) {
        if (args.length == 0) {
            usage();
            return;
        }
        String cmd = args[0];
        try {
            switch (cmd) {
                case "list" -> list();
                case "download" -> download(args);
                case "verify" -> verify(args);
                case "delete" -> delete(args);
                case "delete-all" -> deleteAll();
                case "run" -> run(args);
                case "use-local" -> useLocal(args);
                default -> usage();
            }
        } catch (Exception e) {
            System.err.println("LỖI: " + e.getMessage());
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- lệnh đọc

    private static void list() {
        ModelManager mgr = ModelManager.withDefaults();
        System.out.println("Thư mục cache : " + mgr.repository().root());
        System.out.printf(Locale.ROOT, "Dung lượng    : %s%n", human(mgr.diskUsageBytes()));
        System.out.println();
        System.out.printf(Locale.ROOT, "%-18s %-28s %-14s %12s%n", "ID", "FILE", "TRẠNG THÁI", "KÍCH THƯỚC");
        for (ModelSpec s : ModelCatalog.all()) {
            ModelStatus st = mgr.status(s);
            String size = st.isReady() ? human(sizeOf(mgr, s)) : human(s.sizeBytes());
            System.out.printf(Locale.ROOT, "%-18s %-28s %-14s %12s%n",
                    s.id(), s.fileName(), st + (st.isReady() ? " (dùng được)" : ""), size);
        }
        System.out.println();
        System.out.println("Lệnh: download --id <id> | verify --id <id> | delete --id <id> | delete-all | run --id <id> ...");
    }

    private static void download(String[] args) {
        ModelSpec spec = ModelCatalog.byId(opt(args, "--id", ""));
        boolean force = has(args, "--force");
        ModelManager mgr = ModelManager.withDefaults();
        long t0 = System.nanoTime();
        Path p = mgr.download(spec, force, DownloadProgress.toConsole());
        System.out.println();
        System.out.println("Sẵn sàng : " + p);
        System.out.printf(Locale.ROOT, "Thời gian: %.1fs — SHA-256: %s%n",
                (System.nanoTime() - t0) / 1e9,
                (spec.sha256Hex() == null ? "(catalog chưa công bố — dùng lệnh verify để ghim)" : spec.sha256Hex()));
    }

    private static void verify(String[] args) {
        ModelSpec spec = ModelCatalog.byId(opt(args, "--id", ""));
        ModelManager mgr = ModelManager.withDefaults();
        long t0 = System.nanoTime();
        String hash = mgr.verify(spec);
        System.out.println("OK — file trên đĩa khớp nguồn công bố.");
        System.out.println("SHA-256: " + hash);
        System.out.printf(Locale.ROOT, "Thời gian: %.1fs%n", (System.nanoTime() - t0) / 1e9);
    }

    private static void delete(String[] args) {
        ModelSpec spec = ModelCatalog.byId(opt(args, "--id", ""));
        ModelManager mgr = ModelManager.withDefaults();
        long freed = mgr.delete(spec);
        System.out.printf(Locale.ROOT, "Đã xoá %s khỏi máy (giải phóng %s).%n",
                spec.id(), human(freed));
    }

    private static void deleteAll() {
        ModelManager mgr = ModelManager.withDefaults();
        long freed = mgr.deleteAll();
        System.out.printf(Locale.ROOT, "Đã xoá sạch cache — giải phóng %s.%n", human(freed));
    }

    // ---------------------------------------------------------------- lệnh chạy model (cần lib)

    private static void run(String[] args) {
        String id = opt(args, "--id", null);
        String prompt = opt(args, "--prompt", "Xin chào Qwen3 qua Rust core!");
        int maxTokens = Integer.parseInt(opt(args, "--max-tokens", "64"));
        boolean stream = has(args, "--stream");
        String engine = opt(args, "--engine", "mistralrs");
        int contextLen = Integer.parseInt(opt(args, "--context-len", "4096"));

        try (QwenRuntime rt = runtimeOf(args, id)) {
            if (id != null) {
                rt.switchModel(ModelCatalog.byId(id), DownloadProgress.toConsole());
                System.out.println("active   : " + rt.activeSpec().id() + " → " + rt.activePath());
            }
            System.out.println("gate     : " + rt.gateStats().summary());
            GenParams params = GenParams.builder().maxTokens(maxTokens).seed(42).build();

            if (stream) {
                long t0 = System.nanoTime();
                var session = rt.generateStream(prompt, params, token -> {
                    System.out.print(token);
                    System.out.flush();
                    return true;
                });
                System.out.println();
                System.out.printf(Locale.ROOT, "[stream] TTFT=%.1fms | %.1f tok/s | cancelled=%s%n",
                        session.stats() == null ? 0 : session.stats().lastTtftMs(),
                        session.stats() == null ? 0 : session.stats().avgTokPerSec(),
                        session.cancelled());
                System.out.printf(Locale.ROOT, "[wall]   %.1fms%n", (System.nanoTime() - t0) / 1e6);
            } else {
                long t0 = System.nanoTime();
                String text = rt.generate(prompt, params);
                System.out.println("output   : " + text);
                System.out.printf(Locale.ROOT, "[wall]   %.1fms%n", (System.nanoTime() - t0) / 1e6);
            }
            System.out.println("engineStats: " + rt.stats().summary());
            System.out.println("gateStats  : " + rt.gateStats().summary());
        }
    }

    private static void useLocal(String[] args) {
        String path = opt(args, "--path", "");
        String prompt = opt(args, "--prompt", "Xin chào Qwen3 qua Rust core!");
        int maxTokens = Integer.parseInt(opt(args, "--max-tokens", "64"));
        boolean stream = has(args, "--stream");

        try (QwenRuntime rt = runtimeOf(args, null)) {
            rt.switchModel(Path.of(path)); // pre-download + load từ đường dẫn cục bộ — không tải
            System.out.println("active   : (file cục bộ) → " + rt.activePath());
            GenParams params = GenParams.builder().maxTokens(maxTokens).seed(42).build();
            if (stream) {
                var session = rt.generateStream(prompt, params, token -> {
                    System.out.print(token);
                    System.out.flush();
                    return true;
                });
                System.out.println();
                System.out.printf(Locale.ROOT, "[stream] TTFT=%.1fms | %.1f tok/s%n",
                        session.stats() == null ? 0 : session.stats().lastTtftMs(),
                        session.stats() == null ? 0 : session.stats().avgTokPerSec());
            } else {
                System.out.println("output   : " + rt.generate(prompt, params));
            }
            System.out.println("gateStats: " + rt.gateStats().summary());
        }
    }

    /** Runtime với engine rust qua --lib/QRS_LIB_PATH; engine reference chỉ dùng cho smoke nhanh. */
    private static QwenRuntime runtimeOf(String[] args, String id) {
        String lib = opt(args, "--lib", System.getenv("QRS_LIB_PATH"));
        String engine = opt(args, "--engine", "mistralrs");
        int contextLen = Integer.parseInt(opt(args, "--context-len", "4096"));
        int threads = Integer.parseInt(opt(args, "--threads", "0"));

        RustConfig config = RustConfig.builder()
                .engine(engine)
                .contextLen(contextLen)
                .nThreads(threads)
                .build();

        QwenRuntime.Builder b = QwenRuntime.builder().gateOptions(
                vn.io.devhub.qwen.gate.MemoryGateOptions.fromSystemProperties());
        if (lib != null && !lib.isBlank()) {
            System.out.println("library  : " + lib);
            b.rust(Path.of(lib), config);
        } else {
            System.out.println("library  : (loadDefault — QRS_LIB_PATH/loadLibrary)");
            b.rustDefault(config);
        }
        if (id != null && ModelCatalog.byIdOrNull(id) != null) {
            b.defaultModel(ModelCatalog.byId(id)); // lazy — chỉ dùng khi chưa switch gì
        }
        return b.build();
    }

    // ---------------------------------------------------------------- helpers

    private static long sizeOf(ModelManager mgr, ModelSpec s) {
        try {
            return java.nio.file.Files.size(mgr.localPath(s));
        } catch (Exception e) {
            return 0;
        }
    }

    static String human(long b) {
        if (b >= 1L << 30) return String.format(Locale.ROOT, "%.2f GiB", b / (double) (1L << 30));
        if (b >= 1L << 20) return String.format(Locale.ROOT, "%.1f MiB", b / (double) (1L << 20));
        if (b >= 1L << 10) return String.format(Locale.ROOT, "%.1f KiB", b / (double) (1L << 10));
        return b + " B";
    }

    static void usage() {
        System.out.println("""
                Quản lý model cho qwen-java SDK:
                  list                                     # catalog + trạng thái cache
                  download --id <id> [--force]             # tải nếu thiếu (force: tải lại từ đầu)
                  verify   --id <id>                       # kiểm tra size + SHA-256
                  delete   --id <id>                       # xoá model trên máy
                  delete-all                               # xoá toàn bộ cache
                  run --id <id> --lib <so> [--engine mistralrs]
                      [--stream] [--max-tokens 64] [--prompt "..."]
                  use-local --path <file.gguf> --lib <so> [--stream] [--prompt "..."]
                Thư mục cache: -Dqwen.model.dir=... hoặc QWEN_MODEL_DIR (mặc định ~/.cache/devhubai/models)""");
    }

    static boolean has(String[] args, String flag) {
        for (String a : args) if (flag.equals(a)) return true;
        return false;
    }

    static String opt(String[] args, String key, String fallback) {
        for (int i = 0; i < args.length - 1; i++) {
            if (key.equals(args[i])) return args[i + 1];
        }
        return fallback;
    }
}
