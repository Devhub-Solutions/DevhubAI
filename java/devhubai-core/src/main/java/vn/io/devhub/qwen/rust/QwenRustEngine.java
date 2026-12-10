package vn.io.devhub.qwen.rust;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.QwenFfmException;
import vn.io.devhub.qwen.api.StreamSession;
import vn.io.devhub.qwen.api.TokenCallback;
import vn.io.devhub.qwen.api.RustConfig;

import java.lang.ref.Cleaner;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cài đặt {@link QwenEngineSpi} trên Rust core. Vòng đời:
 * <pre>
 *   try (QwenEngineSpi engine = new QwenRustEngine(core, config)) {
 *       engine.loadModel(Path.of("qwen3-0.6b-q4k.gguf"));
 *       String text = engine.generate("Xin chào", GenParams.defaults());
 *   } // close() → qrs_engine_free; Cleaner chỉ là lưới an toàn nếu quên close
 * </pre>
 * Thread-safety: {@link #generate} và {@link #generateStream} KHÔNG khoá JVM —
 * engine native tự guard 1 run đồng thời bằng {@code ERR_BUSY} (gọi song song nhận
 * {@link QwenFfmException} sạch thay vì block); {@link #loadModel} khoá nội bộ
 * để không nạp đè model trong khi run đang chạy.
 */
public final class QwenRustEngine implements QwenEngineSpi {

    public static final String NAME = "qwen-rust-core";

    private static final Cleaner CLEANER = Cleaner.create();

    private final QwenRustCore core;
    private final long handle;
    private final State nativeState;
    private final Cleaner.Cleanable cleanable;
    private final Object runLock = new Object();

    /** Đối tượng theo dõi vòng đời native cho Cleaner. */
    private static final class State implements Runnable {
        final QwenRustCore core;
        final long handle;
        final AtomicBoolean freed = new AtomicBoolean(false);

        State(QwenRustCore core, long handle) {
            this.core = core;
            this.handle = handle;
        }

        @Override
        public void run() {
            if (freed.compareAndSet(false, true)) {
                core.engineFree(handle);
            }
        }
    }

    public QwenRustEngine(QwenRustCore core, RustConfig config) {
        Objects.requireNonNull(core, "core");
        Objects.requireNonNull(config, "config");
        this.core = core;
        this.handle = core.engineNew(config.toJson());
        this.nativeState = new State(core, handle);
        this.cleanable = CLEANER.register(this, nativeState);
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String version() {
        return core.version();
    }

    @Override
    public int abiVersion() {
        return core.abiVersion();
    }

    @Override
    public int detectIsa() {
        return core.detectIsa();
    }

    @Override
    public void loadModel(Path modelPath) {
        Objects.requireNonNull(modelPath, "modelPath");
        synchronized (runLock) {
            core.loadModel(handle, modelPath.toString());
        }
    }

    @Override
    public boolean isLoaded() {
        return stats().modelLoaded();
    }

    @Override
    public String generate(String prompt, GenParams params) {
        Objects.requireNonNull(prompt, "prompt");
        // KHÔNG khoá JVM ở đây: native tự guard 1-run/engine bằng ERR_BUSY —
        // gọi đồng thời sẽ nhận QwenFfmException(ERR_BUSY) thay vì block.
        String json = core.generate(handle, prompt, params.toJson());
        // qrs_generate trả JSON envelope; API này trả đúng phần text.
        return JsonUtil.getString(json, "text", "");
    }

    /** JSON envelope gốc của lần generate cuối (tiện logging/đo lường). */
    public String generateEnvelope(String prompt, GenParams params) {
        return core.generate(handle, prompt, params.toJson());
    }

    @Override
    public StreamSession generateStream(String prompt, GenParams params, TokenCallback callback) {
        Objects.requireNonNull(prompt, "prompt");
        Objects.requireNonNull(callback, "callback");
        StringBuilder text = new StringBuilder(256);
        AtomicReference<String> statsJson = new AtomicReference<>(null);
        TokenCallback collecting = new TokenCallback() {
            @Override
            public boolean onToken(String token) {
                text.append(token);
                return callback.onToken(token);
            }

            @Override
            public boolean onStats(String json) {
                statsJson.set(json);
                return callback.onStats(json);
            }

            @Override
            public void onDone() {
                callback.onDone();
            }
        };
        // KHÔNG khoá JVM: native ERR_BUSY là guard chuẩn (xem generate()).
        int rc = core.generateStream(handle, prompt, params.toJson(), collecting);
        if (rc != ErrorCodes.OK && rc != ErrorCodes.ERR_CANCELLED) {
            throw new QwenFfmException(rc, core.lastError());
        }
        boolean cancelled = rc == ErrorCodes.ERR_CANCELLED;
        EngineStats stats;
        if (statsJson.get() != null) {
            stats = EngineStats.parse(statsJson.get());
        } else if (cancelled) {
            // Run huỷ không phát sự kiện STATS — fallback đọc stats hiện tại
            stats = EngineStats.parse(core.statsJson(handle));
        } else {
            stats = null;
        }
        return new StreamSession(text.toString(), cancelled, stats);
    }

    @Override
    public void cancel() {
        core.engineCancel(handle);
    }

    @Override
    public EngineStats stats() {
        return EngineStats.parse(core.statsJson(handle));
    }

    /** Handle native (dùng cho test và benchmark). */
    public long nativeHandle() {
        return handle;
    }

    @Override
    public void close() {
        cleanable.clean(); // gọi State.run() đúng một lần: engineFree(handle)
    }
}
