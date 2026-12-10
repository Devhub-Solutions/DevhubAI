package vn.io.devhub.qwen.rust;

import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.QwenFfmException;
import vn.io.devhub.qwen.api.TokenCallback;

import java.lang.foreign.Arena;
import java.lang.foreign.AddressLayout;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Binding FFM (JEP 454, JDK 22+/25) cho libqwen_rs_core — C ABI {@code qrs_*}.
 *
 * <p>Chính sách bộ nhớ (chi tiết trong docs/ABI-SPI.md):</p>
 * <ul>
 *   <li>Mọi buffer truyền xuống Rust được cấp trong {@link Arena} của Java;
 *       Rust chỉ ghi vào đó, không bao giờ cấp phát chuỗi phải free tay.</li>
 *   <li>Library load bằng {@link SymbolLookup#libraryLookup(Path, Arena)}
 *       với {@link Arena#global()} — sống bằng tiến trình, không unload giữa chừng.</li>
 *   <li>Upcall stream: stub nằm trong {@code Arena.ofShared()} riêng, đóng ngay
 *       sau khi lời gọi downcall đồng bộ kết thúc; token được copy trong upcall.</li>
 * </ul>
 */
public final class QwenRustCore implements AutoCloseable {

    /** Phiên bản hợp đồng ABI mà binding này expect — lệch là fail-fast lúc load. */
    public static final int EXPECTED_ABI_VERSION = 1;

    public static final int EVENT_TOKEN = 0;
    public static final int EVENT_STATS = 1;
    public static final int EVENT_DONE = 2;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final ValueLayout.OfLong JAVA_LONG = ValueLayout.JAVA_LONG;
    private static final ValueLayout.OfInt JAVA_INT = ValueLayout.JAVA_INT;
    private static final AddressLayout ADDRESS = ValueLayout.ADDRESS;
    private static final ValueLayout.OfByte JAVA_BYTE = ValueLayout.JAVA_BYTE;

    /** Descriptor của callback C: (user_data, token_ptr, token_len, kind) -> i32. */
    private static final FunctionDescriptor TOKEN_CB_DESCRIPTOR = FunctionDescriptor.of(
            JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT);

    private final String libraryDescription;
    private final MethodHandle abiVersion;
    private final MethodHandle version;
    private final MethodHandle detectIsa;
    private final MethodHandle engineNew;
    private final MethodHandle engineFree;
    private final MethodHandle activeEngines;
    private final MethodHandle loadModel;
    private final MethodHandle generate;
    private final MethodHandle generateStream;
    private final MethodHandle engineCancel;
    private final MethodHandle statsJson;
    private final MethodHandle lastError;
    private final MethodHandle lastErrorCode;
    private final MethodHandle noop;

    /** Callback đang gắn với thread hiện tại (upcall chạy trên cùng thread downcall). */
    private static final ThreadLocal<TokenCallback> CURRENT_CB = new ThreadLocal<>();

    private QwenRustCore(String libraryDescription, SymbolLookup lib) {
        this.libraryDescription = libraryDescription;
        this.abiVersion = down(lib, "qrs_abi_version", FunctionDescriptor.of(JAVA_INT));
        this.version = down(lib, "qrs_version", FunctionDescriptor.of(ADDRESS));
        this.detectIsa = down(lib, "qrs_detect_isa", FunctionDescriptor.of(JAVA_INT));
        this.engineNew = down(lib, "qrs_engine_new", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        this.engineFree = down(lib, "qrs_engine_free", FunctionDescriptor.of(JAVA_INT, JAVA_LONG));
        this.activeEngines = down(lib, "qrs_active_engines", FunctionDescriptor.of(JAVA_INT));
        this.loadModel = down(lib, "qrs_load_model",
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG, ADDRESS, ADDRESS));
        this.generate = down(lib, "qrs_generate", FunctionDescriptor.of(
                JAVA_INT, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
        this.generateStream = down(lib, "qrs_generate_stream", FunctionDescriptor.of(
                JAVA_INT, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS));
        this.engineCancel = down(lib, "qrs_engine_cancel", FunctionDescriptor.of(JAVA_INT, JAVA_LONG));
        this.statsJson = down(lib, "qrs_stats_json",
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS));
        this.lastError = down(lib, "qrs_last_error", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));
        this.lastErrorCode = down(lib, "qrs_last_error_code", FunctionDescriptor.of(JAVA_INT));
        this.noop = down(lib, "qrs_noop", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
    }

    private static MethodHandle down(SymbolLookup lib, String symbol, FunctionDescriptor fd) {
        MemorySegment addr = lib.find(symbol).orElseThrow(() ->
                new UnsatisfiedLinkError("Không tìm thấy symbol \"" + symbol
                        + "\" — thư viện sai phiên bản ABI hoặc không phải libqwen_rs_core"));
        return LINKER.downcallHandle(addr, fd);
    }

    /**
     * Load theo thứ tự "tải về dùng được": {@code -Dqwen.rust.library-path} /
     * {@code QRS_LIB_PATH} → native bundled trong classpath → cache của lần tải
     * trước → tự tải từ GitHub Release (SHA-256 được kiểm tra trước khi nạp) →
     * {@code System.loadLibrary}. Chi tiết: {@link NativeLibLoader}.
     */
    public static QwenRustCore loadDefault() {
        String prop = System.getProperty("qwen.rust.library-path");
        String env = System.getenv("QRS_LIB_PATH");
        for (String candidate : new String[]{prop, env}) {
            if (candidate != null && !candidate.isBlank() && java.nio.file.Files.exists(Path.of(candidate.trim()))) {
                return load(Path.of(candidate.trim()));
            }
        }
        java.nio.file.Path resolved;
        try {
            resolved = NativeLibLoader.resolve(true);
        } catch (java.io.IOException e) {
            // Checksum lệch / native chưa xác thực — lỗi bảo mật, KHÔNG fallback
            // sang cách nạp khác với file đã bị can thiệp.
            String msg = e.getMessage();
            throw new UnsatisfiedLinkError(msg != null ? msg : e.toString());
        }
        if (resolved != null) {
            // libraryDescription = đường dẫn tuyệt đối sau khi bung cache — đủ để debug
            return load(resolved);
        }
        try {
            System.loadLibrary("qwen_rs_core");
            return new QwenRustCore("System.loadLibrary(qwen_rs_core)", SymbolLookup.loaderLookup());
        } catch (UnsatisfiedLinkError e) {
            throw new UnsatisfiedLinkError(NativeLibLoader.explainFailure(e.getMessage()));
        }
    }

    /** Load thư viện từ đường dẫn tuyệt đối/relative; library sống bằng tiến trình. */
    public static QwenRustCore load(Path libraryPath) {
        Path abs = libraryPath.toAbsolutePath();
        QwenRustCore core = new QwenRustCore(abs.toString(), SymbolLookup.libraryLookup(abs, Arena.global()));
        int abi = core.abiVersion();
        if (abi != EXPECTED_ABI_VERSION) {
            throw new UnsatisfiedLinkError("ABI lệch: thư viện " + abs
                    + " có qrs_abi_version=" + abi + ", binding cần " + EXPECTED_ABI_VERSION
                    + " — rebuild Rust core hoặc nâng binding");
        }
        return core;
    }

    public String libraryDescription() {
        return libraryDescription;
    }

    // ------------------------------------------------------------------
    // ABI: thông tin môi trường
    // ------------------------------------------------------------------

    public int abiVersion() {
        try {
            return (int) abiVersion.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Chuỗi phiên bản tĩnh: "qwen-rust-core x.y.z (engine=...) abi=N". */
    public String version() {
        try {
            MemorySegment p = (MemorySegment) version.invokeExact();
            // Segment trả về từ ADDRESS có byteSize=0 → reinterpret trước khi đọc
            // (chuỗi tĩnh sống bằng tiến trình nên đọc an toàn).
            return p.reinterpret(256).getString(0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Bitmask ISA runtime (bit0=SCALAR, bit1=AVX2, bit2=AVX512F, bit3=VNNI, bit4=BF16, bit5=NEON, bit6=F16C). */
    public int detectIsa() {
        try {
            return (int) detectIsa.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public int activeEngines() {
        try {
            return (int) activeEngines.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Microbenchmark FFI overhead: tăng 1 đơn vị rồi trả về. */
    public int noop(int x) {
        try {
            return (int) noop.invokeExact(x);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ------------------------------------------------------------------
    // ABI: vòng đời engine
    // ------------------------------------------------------------------

    /** Trả handle > 0, hoặc mã lỗi âm (kèm exception khi < 0). */
    public long engineNew(String configJson) {
        try (Arena call = Arena.ofConfined()) {
            MemorySegment cfg = (configJson == null || configJson.isBlank())
                    ? MemorySegment.NULL
                    : call.allocateFrom(configJson);
            long handle = (long) engineNew.invokeExact(cfg);
            if (handle < 0) {
                throw exception((int) handle);
            }
            return handle;
        } catch (QwenFfmException e) {
            throw e;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Giải phóng engine; idempotent (lần thứ hai trả ERR_STALE_HANDLE — bỏ qua). */
    public void engineFree(long handle) {
        try {
            int rc = (int) engineFree.invokeExact(handle);
            if (rc != ErrorCodes.OK && rc != ErrorCodes.ERR_STALE_HANDLE) {
                throw exception(rc);
            }
        } catch (QwenFfmException e) {
            throw e;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public void engineCancel(long handle) {
        try {
            int rc = (int) engineCancel.invokeExact(handle);
            if (rc != ErrorCodes.OK) {
                throw exception(rc);
            }
        } catch (QwenFfmException e) {
            throw e;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ------------------------------------------------------------------
    // ABI: model + inference
    // ------------------------------------------------------------------

    public void loadModel(long handle, String modelPath) {
        try (Arena call = Arena.ofConfined()) {
            MemorySegment path = call.allocateFrom(modelPath);
            int rc = (int) loadModel.invokeExact(handle, path, MemorySegment.NULL);
            if (rc != ErrorCodes.OK) {
                throw exception(rc);
            }
        } catch (QwenFfmException e) {
            throw e;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Sinh văn bản đồng bộ. Pattern buffer-fill hai lượt: nếu Rust trả
     * ERR_BUFFER_TOO_SMALL, đọc *out_len rồi cấp buffer lớn hơn và gọi lại —
     * tất cả trong cùng Arena của lời gọi nên không rò rỉ.
     */
    public String generate(long handle, String prompt, String paramsJson) {
        byte[] promptBytes = prompt.getBytes(StandardCharsets.UTF_8);
        try (Arena call = Arena.ofConfined()) {
            MemorySegment promptSeg = promptBytes.length == 0
                    ? MemorySegment.NULL
                    : call.allocateFrom(JAVA_BYTE, promptBytes);
            MemorySegment paramsSeg = (paramsJson == null || paramsJson.isBlank())
                    ? MemorySegment.NULL
                    : call.allocateFrom(paramsJson);
            int cap = 512;
            while (true) {
                MemorySegment buf = call.allocate(cap, 16);
                MemorySegment outLen = call.allocate(JAVA_LONG, 8);
                int rc = (int) generate.invokeExact(handle, promptSeg,
                        (long) promptBytes.length, paramsSeg, buf, (long) cap, outLen);
                if (rc == ErrorCodes.ERR_BUFFER_TOO_SMALL) {
                    long needed = outLen.get(JAVA_LONG, 0);
                    cap = (int) Math.min(Integer.MAX_VALUE - 16, Math.max(cap * 2, needed + 64));
                    continue;
                }
                if (rc != ErrorCodes.OK) {
                    throw exception(rc);
                }
                return buf.getString(0); // Rust ghi NUL-terminated UTF-8
            }
        } catch (QwenFfmException e) {
            throw e;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Sinh văn bản stream với upcall stub. Stub nằm trong Arena.ofShared riêng,
     * đóng sau khi downcall đồng bộ hoàn tất; callback chỉ được gọi trong suốt
     * lời gọi nên không có race.
     */
    public int generateStream(long handle, String prompt, String paramsJson, TokenCallback callback) {
        byte[] promptBytes = prompt.getBytes(StandardCharsets.UTF_8);
        Arena stubArena = Arena.ofShared();
        try {
            MethodHandle bound = MethodHandles.lookup()
                    .bind(this, "upcallDispatch",
                            MethodType.methodType(int.class, MemorySegment.class, long.class, int.class));
            MethodHandle upcall = MethodHandles.dropArguments(bound, 0, MemorySegment.class);
            MemorySegment stub = LINKER.upcallStub(upcall, TOKEN_CB_DESCRIPTOR, stubArena);
            try (Arena call = Arena.ofConfined()) {
                MemorySegment promptSeg = promptBytes.length == 0
                        ? MemorySegment.NULL
                        : call.allocateFrom(JAVA_BYTE, promptBytes);
                MemorySegment paramsSeg = (paramsJson == null || paramsJson.isBlank())
                        ? MemorySegment.NULL
                        : call.allocateFrom(paramsJson);
                CURRENT_CB.set(callback);
                try {
                    return (int) generateStream.invokeExact(handle, promptSeg,
                            (long) promptBytes.length, paramsSeg, stub, MemorySegment.NULL);
                } finally {
                    CURRENT_CB.remove();
                }
            }
        } catch (Throwable t) {
            throw rethrow(t);
        } finally {
            stubArena.close();
        }
    }

    /** Điểm vào của FFM upcall — KHÔNG gọi trực tiếp từ Java. */
    int upcallDispatch(MemorySegment tokenPtr, long tokenLen, int kind) {
        TokenCallback cb = CURRENT_CB.get();
        if (cb == null) {
            return 1; // không có callback → cứ để stream chạy hết
        }
        if (kind == EVENT_DONE) {
            cb.onDone();
            return 1;
        }
        // tokenPtr chỉ hợp lệ trong lúc callback chạy: COPY NGAY.
        String payload;
        if (tokenLen <= 0 || tokenPtr.equals(MemorySegment.NULL)) {
            payload = "";
        } else {
            // reinterpret: cách chuẩn để nhìn target của pointer nhận từ upcall
            // với kích thước runtime; copy NGAY nên không giữ view sau callback.
            var view = tokenPtr.reinterpret(tokenLen, Arena.global(), null);
            payload = new String(view.toArray(JAVA_BYTE), StandardCharsets.UTF_8);
        }
        if (kind == EVENT_STATS) {
            return cb.onStats(payload) ? 1 : 0;
        }
        return cb.onToken(payload) ? 1 : 0;
    }

    public String statsJson(long handle) {
        try (Arena call = Arena.ofConfined()) {
            int cap = 2048;
            while (true) {
                MemorySegment buf = call.allocate(cap, 16);
                MemorySegment outLen = call.allocate(JAVA_LONG, 8);
                int rc = (int) statsJson.invokeExact(handle, buf, (long) cap, outLen);
                if (rc == ErrorCodes.ERR_BUFFER_TOO_SMALL) {
                    long needed = outLen.get(JAVA_LONG, 0);
                    cap = (int) Math.min(Integer.MAX_VALUE - 16, Math.max(cap * 2, needed + 64));
                    continue;
                }
                if (rc != ErrorCodes.OK) {
                    throw exception(rc);
                }
                return buf.getString(0);
            }
        } catch (QwenFfmException e) {
            throw e;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ------------------------------------------------------------------
    // ABI: lỗi TLS
    // ------------------------------------------------------------------

    /** Mã lỗi cuối cùng của thread hiện tại. */
    public int lastErrorCode() {
        try {
            return (int) lastErrorCode.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Thông điệp lỗi cuối cùng của thread hiện tại (bởi qrs_last_error). */
    public String lastError() {
        try (Arena call = Arena.ofConfined()) {
            int cap = 4096;
            MemorySegment buf = call.allocate(cap, 16);
            int n = (int) lastError.invokeExact(buf, (long) cap);
            if (n < 0) {
                // BUFFER_TOO_SMALL hiếm khi xảy ra với 4KB (Rust cắt ở 2048 ký tự)
                buf = call.allocate(8192, 16);
                n = (int) lastError.invokeExact(buf, 8192L);
                if (n < 0) {
                    return "";
                }
            }
            return n == 0 ? "" : new String(buf.asSlice(0, n).toArray(JAVA_BYTE), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Đọc thông điệp lỗi TLS ngay sau lời gọi lỗi và đóng gói thành exception. */
    private QwenFfmException exception(int code) {
        return new QwenFfmException(code, lastError());
    }

    static QwenFfmException fromLastError(QwenRustCore core, int code) {
        return new QwenFfmException(code, core.lastError());
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new IllegalStateException("FFM call thất bại", t);
    }

    @Override
    public void close() {
        // Library sống bằng tiến trình (Arena.global()) — không unload.
        // Giữ API AutoCloseable để dùng thống nhất trong try-with-resources.
    }
}
