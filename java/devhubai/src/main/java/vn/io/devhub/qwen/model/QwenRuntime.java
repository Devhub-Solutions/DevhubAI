package vn.io.devhub.qwen.model;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.QwenFfmException;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.api.StreamSession;
import vn.io.devhub.qwen.api.TokenCallback;
import vn.io.devhub.qwen.gate.GatedEngine;
import vn.io.devhub.qwen.gate.MemoryGate;
import vn.io.devhub.qwen.gate.MemoryGateOptions;
import vn.io.devhub.qwen.rust.QwenRustCore;
import vn.io.devhub.qwen.rust.QwenRustEngine;

import java.nio.file.Path;
import java.util.Objects;

/**
 * <b>Một cửa cho toàn dự án</b> — facade duy nhất gộp vòng đời model
 * ({@link ModelManager}) và suy luận qua gate bộ nhớ ({@link GatedEngine}).
 * Lập trình viên ở BẤT KỲ đâu trong dự án (service, controller, CLI, batch job)
 * đều gọi vào đây; bên trong tự lo: tải model nếu thiếu, nạp từ đĩa nếu có,
 * chỉ cho suy luận khi RAM đủ, xếp hàng khi bận — không ai phải nhớ luật.
 *
 * <h2>Vòng đời (lazy hết mức — import thư viện/khởi tạo runtime KHÔNG tải gì)</h2>
 * <pre>
 * // 1) Tạo runtime: KHÔNG I/O model, KHÔNG mạng — chỉ nạp lib native (vài MB)
 * QwenRuntime qwen = QwenRuntime.builder()
 *         .rust(Path.of("target/release/libqwen_rs_core.so"), RustConfig.defaults())
 *         .modelDir(Path.of("/var/cache/devhubai/models"))
 *         .defaultModel(ModelCatalog.QWEN3_1_7B_Q4_K_M)   // chỉ GHI NHỚ, chưa tải/nạp
 *         .build();
 *
 * // 2) Dùng ở nhiều nơi — model chỉ tải nếu thiếu, chỉ nạp khi lần dùng đầu:
 * String out = qwen.generate("Giải thích FFM trong Java 25", GenParams.defaults());
 *
 * // 3) Chuyển model (tải nếu thiếu → đóng model cũ → nạp model mới qua gate):
 * qwen.switchModel(ModelCatalog.QWEN3_0_6B_Q4_K_M);
 *
 * // 4) Quản lý: tải trước, xác minh, dọn dẹp…
 * qwen.models().download(ModelCatalog.QWEN3_0_6B_Q4_K_M, true, DownloadProgress.toConsole());
 * qwen.models().verify(ModelCatalog.QWEN3_1_7B_Q4_K_M);
 * qwen.models().delete(ModelCatalog.QWEN3_0_6B_Q4_K_M); // xoá model trên đĩa
 * </pre>
 *
 * <h2>Quy tắc an toàn bộ nhớ khi switch</h2>
 * Trên máy 4 GB KHÔNG thể giữ 2 model cùng lúc (peak 1.7B ≈ 2,92 GB), nên
 * {@code switchModel} luôn <b>đóng model cũ trước</b> (trả slot gate + giải
 * phóng RAM native), sau đó mới nạp model mới — qua gate: thiếu RAM là chờ
 * đến timeout rồi báo {@code ERR_MEM_GATE}. Nếu nạp mới thất bại thì runtime
 * ở trạng thái CHƯA có model; lần {@code generate} sau sẽ lazy-nạp lại model
 * mặc định. Hóa đơn rõ ràng, không có khoảnh khắc 2 model cùng nạp.
 *
 * <h2>An toàn luồng</h2>
 * {@code generate/generateStream} và {@code switchModel} chia sẻ một khoá
 * runtime: switch chờ run hiện tại xong; run đè lên lúc switch là không thể.
 * Đây đúng đặc tính máy edge 1-run đồng thời của gate (max-runs=1 mặc định).
 */
public final class QwenRuntime implements AutoCloseable {

    /** Nguồn tạo engine thô (chưa bọc gate) — cắm được fake cho test. */
    public interface EngineFactory {
        QwenEngineSpi create();
    }

    private final ModelManager models;
    private final EngineFactory factory;
    private final MemoryGate gate;
    private final MemoryGateOptions gateOptions;
    private final ModelSpec defaultSpec;   // nullable
    private final Path defaultLocal;       // nullable, ưu tiên theo thứ tự đặt
    private final Object engineLock = new Object();

    private QwenEngineSpi engine;          // đã bọc gate
    private ModelSpec activeSpec;          // spec của model đang nạp (null nếu dùng local)
    private Path activePath;               // đường dẫn file đang nạp

    private QwenRuntime(Builder b) {
        this.models = b.models;
        this.factory = b.factory;
        this.gate = b.gate;
        this.gateOptions = b.gateOptions;
        this.defaultSpec = b.defaultSpec;
        this.defaultLocal = b.defaultLocal;
    }

    public static Builder builder() {
        return new Builder();
    }

    // ------------------------------------------------------------ model lifecycle (uỷ quyền cho manager)

    /** Manager model của runtime (download/verify/delete/diskUsage…). */
    public ModelManager models() {
        return models;
    }

    /**
     * Chuyển model theo id catalog: tải nếu THIẾU (lazy), có sẵn là dùng ngay,
     * đóng model cũ trước khi nạp model mới (an toàn 4 GB). Không cần engine
     * factory nếu chỉ thao tác model — nhưng switch cần engine.
     */
    public void switchModel(ModelSpec spec, DownloadProgress progress) {
        Objects.requireNonNull(spec, "spec");
        Path path = models.ensureDownloaded(spec, progress);
        doSwitch(path, spec);
    }

    /** Bản rút gọn không quan tâm tiến trình tải. */
    public void switchModel(ModelSpec spec) {
        switchModel(spec, DownloadProgress.none());
    }

    /**
     * Chuyển sang file cục bộ có sẵn — "pre-download + load từ đường dẫn cục
     * bộ": không tải, không chạm cache; model phải nằm sẵn trên máy (NAS/USB/
     * thư mục cấu hình riêng). Trên đó áp cùng luật gate khi nạp.
     */
    public void switchModel(Path localModelFile) {
        Path p = ModelManager.requireLocalFile(localModelFile);
        doSwitch(p, null);
    }

    /** Spec của model đang nạp (null nếu dùng file cục bộ lạ hoặc chưa nạp). */
    public ModelSpec activeSpec() {
        synchronized (engineLock) {
            return activeSpec;
        }
    }

    /** Đường dẫn file model đang nạp (null nếu chưa nạp). */
    public Path activePath() {
        synchronized (engineLock) {
            return activePath;
        }
    }

    // ------------------------------------------------------------ suy luận (lazy-load ở lần dùng đầu)

    /** Có model nạp trong engine không. */
    public boolean isLoaded() {
        synchronized (engineLock) {
            return engine != null && engine.isLoaded();
        }
    }

    /**
     * Sinh văn bản đồng bộ. Nếu chưa nạp model: lazy-nạp model mặc định của
     * builder (tải nếu thiếu). Chưa cấu hình mặc định → lỗi hướng dẫn rõ.
     * Giữ khoá runtime suốt run — switch model chờ run xong mới được thực hiện.
     */
    public String generate(String prompt, GenParams params) {
        synchronized (engineLock) {
            QwenEngineSpi e = ensureLoadedLocked();
            return e.generate(prompt, params);
        }
    }

    /** Sinh stream token; ý nghĩa lazy như {@link #generate}. */
    public StreamSession generateStream(String prompt, GenParams params, TokenCallback callback) {
        synchronized (engineLock) {
            QwenEngineSpi e = ensureLoadedLocked();
            return e.generateStream(prompt, params, callback);
        }
    }

    /** Huỷ run hợp tác đang chạy (idempotent, không cần khoá). */
    public void cancel() {
        QwenEngineSpi e = currentEngine();
        if (e != null) e.cancel();
    }

    /** Thống kê engine (token, tốc độ…) — cần model đã nạp. */
    public EngineStats stats() {
        QwenEngineSpi e = currentEngine();
        if (e == null) {
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_NOT_LOADED,
                    "Chưa nạp model — gọi switchModel(...) hoặc generate(...) trước khi đọc stats");
        }
        return e.stats();
    }

    /** Thống kê gate bộ nhớ (đếm vào/khỏi RAM cho health/log). */
    public vn.io.devhub.qwen.gate.GateStats gateStats() {
        return gate.stats();
    }

    @Override public void close() {
        synchronized (engineLock) {
            if (engine != null) {
                engine.close();
                engine = null;
            }
            activeSpec = null;
            activePath = null;
        }
    }

    // ------------------------------------------------------------ internals

    private QwenEngineSpi currentEngine() {
        synchronized (engineLock) {
            return engine;
        }
    }

    /**
     * Đảm bảo có engine nạp model: lần đầu gọi sẽ lazy-nạp model mặc định.
     * BẮT BUỘC gọi khi đang giữ {@code engineLock} (không tự khoá). Trả
     * reference dùng ngay trong cùng khối khoá — không để rò ra ngoài.
     */
    private QwenEngineSpi ensureLoadedLocked() {
        if (engine != null && engine.isLoaded()) {
            return engine;
        }
        // lazy-load model mặc định
        if (defaultLocal != null) {
            Path p = ModelManager.requireLocalFile(defaultLocal);
            doSwitchLocked(p, null);
        } else if (defaultSpec != null) {
            Path p = models.ensureDownloaded(defaultSpec, DownloadProgress.none());
            doSwitchLocked(p, defaultSpec);
        } else {
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_NOT_LOADED,
                    "Chưa chọn model: gọi switchModel(spec/path) hoặc cấu hình "
                            + ".defaultModel(...) khi build QwenRuntime");
        }
        return engine;
    }

    private void doSwitch(Path path, ModelSpec spec) {
        synchronized (engineLock) {
            doSwitchLocked(path, spec);
        }
    }

    /**
     * Trình tự switch an toàn máy 4 GB (giữ khoá suốt):
     * đóng engine cũ (trả slot gate + RAM native) → tạo engine mới → nạp qua
     * gate (slot + RAM check). Load lỗi → đóng engine rác, active=null, ném.
     */
    private void doSwitchLocked(Path path, ModelSpec spec) {
        if (factory == null) {
            throw new IllegalStateException(
                    "QwenRuntime chưa cấu hình engine (dùng .rust(...) hoặc .engineFactory(...))");
        }
        if (engine != null) {
            engine.close(); // giải phóng RAM model cũ + trả slot gate TRƯỚC khi nạp mới
            engine = null;
            activeSpec = null;
            activePath = null;
        }
        QwenEngineSpi raw;
        try {
            raw = factory.create();
        } catch (RuntimeException e) {
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_LOAD_FAILED,
                    "Không tạo được engine từ factory: " + e.getMessage(), e);
        }
        GatedEngine gated = new GatedEngine(raw, gate, gateOptions);
        try {
            gated.loadModel(path); // gate: chờ slot + đủ RAM, quá hạn → ERR_*
        } catch (RuntimeException e) {
            gated.close(); // trả slot nếu đã lấy
            throw e;
        }
        this.engine = gated;
        this.activeSpec = spec;
        this.activePath = path;
    }

    // ------------------------------------------------------------ builder

    public static final class Builder {
        private ModelManager models = ModelManager.withDefaults();
        private EngineFactory factory;
        private MemoryGate gate = MemoryGate.shared();
        private MemoryGateOptions gateOptions = MemoryGateOptions.fromSystemProperties();
        private ModelSpec defaultSpec;
        private Path defaultLocal;

        /** Manager model riêng (đổi thư mục cache, downloader tuỳ chỉnh). */
        public Builder models(ModelManager v) { this.models = Objects.requireNonNull(v); return this; }

        /** Thư mục cache model — bọc {@link ModelManager} mới trên thư mục này. */
        public Builder modelDir(Path dir) {
            this.models = new ModelManager(new ModelRepository(Objects.requireNonNull(dir)));
            return this;
        }

        /** Engine factory tuỳ ý (test dùng fake; prod dùng {@link #rust}). */
        public Builder engineFactory(EngineFactory v) { this.factory = Objects.requireNonNull(v); return this; }

        /**
         * Engine Rust core từ thư viện .so: nạp lib NGAY lúc build (nhẹ — vài
         * MB), model thì KHÔNG nạp/không tải ở đây. Mỗi engine mới tạo sau
         * này dùng chung {@link QwenRustCore} đã nạp.
         */
        public Builder rust(Path libPath, RustConfig config) {
            QwenRustCore core = QwenRustCore.load(Objects.requireNonNull(libPath));
            return engineFactory(() -> new QwenRustEngine(core, Objects.requireNonNull(config)));
        }

        /** Engine Rust core qua {@link QwenRustCore#loadDefault()} (env {@code QRS_LIB_PATH}). */
        public Builder rustDefault(RustConfig config) {
            QwenRustCore core = QwenRustCore.loadDefault();
            return engineFactory(() -> new QwenRustEngine(core, Objects.requireNonNull(config)));
        }

        /** Gate bộ nhớ instance riêng (test probe giả); mặc định gate dùng chung JVM. */
        public Builder gate(MemoryGate v) { this.gate = Objects.requireNonNull(v); return this; }

        /** Options cho gate (ngưỡng RAM, max runs/models…). */
        public Builder gateOptions(MemoryGateOptions v) { this.gateOptions = Objects.requireNonNull(v); return this; }

        /** Model mặc định — lazy: chỉ nhớ tên, tải/nạp ở lần dùng đầu. */
        public Builder defaultModel(ModelSpec v) { this.defaultSpec = Objects.requireNonNull(v); return this; }

        /** File model cục bộ mặc định (không bao giờ tải mạng). */
        public Builder defaultLocal(Path v) { this.defaultLocal = Objects.requireNonNull(v); return this; }

        public QwenRuntime build() {
            if (models == null) throw new IllegalStateException("models phải khác null");
            return new QwenRuntime(this);
        }
    }
}
