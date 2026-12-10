package vn.io.devhub.qwen.gate;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.StreamSession;
import vn.io.devhub.qwen.api.TokenCallback;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Decorator bọc bất kỳ {@link QwenEngineSpi} nào bằng {@link MemoryGate} —
 * điểm then chốt để giải bài toán "call site rải rác khắp dự án nhưng xử lý
 * chỉ khi đủ bộ nhớ":
 *
 * <pre>
 * // Code gọi giữ nguyên 100% chữ ký cũ:
 * QwenEngineSpi engine = QwenEngines.gated(new QwenRustCore(...)...);
 * try (engine) {
 *     engine.loadModel("/models/Qwen3-1.7B-Q4_K_M.gguf"); // gate: slot model + check RAM
 *     String out = engine.generate(prompt, params);        // gate: permit run + check RAM
 * } // close(): trả slot model về gate
 * </pre>
 *
 * <p>Vì {@link GatedEngine} vẫn là {@link QwenEngineSpi}, mọi call site hiện
 * có (CLI, bench, starter Spring, service khác) không phải sửa dòng gọi nào —
 * chỉ đổi <i>điểm tạo engine</i> sang {@link QwenEngines#gated(...)}. Luật bộ
 * nhớ nằm tập trung ở gate, không còn rải {@code if (ram đủ)} thủ công ở từng
 * nơi.</p>
 *
 * <p>Hành vi:</p>
 * <ul>
 *   <li>{@link #loadModel(String)}: kích thước model đo từ file (nếu model-ref là path tồn tại);
 *     nạp đè khi đã giữ slot thì chỉ kiểm RAM ({@link MemoryGate#checkLoadMemory}).
 *     Load lỗi → trả slot ngay.</li>
 *   <li>{@link #generate}/{@link #generateStream}: lấy permit run; thiếu RAM/
 *     lượt → chờ đến timeout rồi ném {@code QwenFfmException(ERR_MEM_GATE /
 *     ERR_GATE_TIMEOUT)} với thông điệp đủ số liệu để xử lý.</li>
 *   <li>Phương thức đọc (stats/cancel/isLoaded/name/...) đi thẳng, không tốn
 *     chi phí gate.</li>
 * </ul>
 */
public final class GatedEngine implements QwenEngineSpi {

    private final QwenEngineSpi delegate;
    private final MemoryGate gate;
    private final MemoryGateOptions opts;
    /** Slot model giữ từ loadModel thành công đến close() (không giữ thì load fail). */
    private volatile GatePermit loadPermit;

    public GatedEngine(QwenEngineSpi delegate, MemoryGateOptions options) {
        this(delegate, MemoryGate.shared(), options);
    }

    /** Biến thể cho test/gate injection: gate instance riêng với probe giả. */
    public GatedEngine(QwenEngineSpi delegate, MemoryGate gate, MemoryGateOptions options) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.opts = Objects.requireNonNull(options, "options");
    }

    @Override
    public String name() {
        return delegate.name(); // giữ đúng tên SPI để discovery/find không lệch
    }

    @Override
    public String version() {
        return delegate.version();
    }

    @Override
    public int abiVersion() {
        return delegate.abiVersion();
    }

    @Override
    public int detectIsa() {
        return delegate.detectIsa();
    }

    @Override
    public void loadModel(String modelRef) {
        Objects.requireNonNull(modelRef, "modelRef");
        long modelBytes = modelBytesOf(modelRef);
        if (loadPermit == null) {
            this.loadPermit = gate.beginLoad(modelBytes); // chờ slot + đủ RAM
        } else {
            gate.checkLoadMemory(modelBytes); // nạp đè: chỉ kiểm RAM, không lấy thêm slot
        }
        try {
            delegate.loadModel(modelRef);
        } catch (RuntimeException e) {
            // load lỗi → native đã giải phóng; trả slot để engine khác dùng máy
            GatePermit p = loadPermit;
            loadPermit = null;
            if (p != null) p.close();
            throw e;
        }
    }

    @Override
    public boolean isLoaded() {
        return delegate.isLoaded();
    }

    @Override
    public String generate(String prompt, GenParams params) {
        try (GatePermit p = gate.beginRun()) {
            return delegate.generate(prompt, params);
        }
    }

    @Override
    public StreamSession generateStream(String prompt, GenParams params, TokenCallback callback) {
        try (GatePermit p = gate.beginRun()) {
            return delegate.generateStream(prompt, params, callback);
        }
    }

    @Override
    public void cancel() {
        delegate.cancel(); // huỷ luôn được phép — cần để thoát run khi RAM căng
    }

    @Override
    public EngineStats stats() {
        return delegate.stats();
    }

    @Override
    public void close() {
        GatePermit p = loadPermit;
        loadPermit = null;
        if (p != null) p.close();
        delegate.close();
    }

    /** Chỉ số gate (đếm granted/denied/wait) — đưa vào log/health. */
    public GateStats gateStats() {
        return gate.stats();
    }

    /** Gate đang bọc engine này. */
    public MemoryGate gate() {
        return gate;
    }

    /** Engine gốc phía sau decorator (tiếp cận API mở rộng nếu cần). */
    public QwenEngineSpi delegate() {
        return delegate;
    }

    @Override
    public String toString() {
        return "GatedEngine[" + delegate.name() + ", " + opts + "]";
    }

    // ---------------------------------------------------------------- internals

    private long modelBytesOf(String modelRef) {
        if (opts.modelSizeBytes() > 0) {
            return opts.modelSizeBytes();
        }
        try {
            // model-ref có thể là pseudo-uri (stub:...) không phải Path hợp lệ trên
            // Windows — InvalidPathException rơi vào catch chung → 0 như cũ.
            return Files.size(Path.of(modelRef));
        } catch (Exception ignored) {
            return 0;
        }
    }
}
