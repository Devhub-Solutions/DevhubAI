package vn.io.devhub.qwen.api;

import java.nio.file.Path;

/**
 * SPI (Service Provider Interface) mà mọi engine backend triển khai để Java
 * "hưởng trọn" — nói chuyện với engine native qua FFM mà không lộ chi tiết ABI.
 *
 * <p>Đóng gói: {@link #close()} phải giải phóng toàn bộ tài nguyên native
 * (quy ước try-with-resources; {@code Cleaner} là lưới an toàn phụ trợ).</p>
 *
 * <p>Concurrency: một engine hỗ trợ <b>một run đồng thời</b> — run thứ hai nhận
 * {@link QwenFfmException} với {@link ErrorCodes#ERR_BUSY}. Tạo engine riêng
 * cho session song song (chi phí nhẹ: registry handle).</p>
 */
public interface QwenEngineSpi extends AutoCloseable {

    /** Tên provider, ví dụ "qwen-rust-core". */
    String name();

    /** Chuỗi phiên bản của thư viện native (gồm engine + abi version). */
    String version();

    /** Phiên bản hợp đồng ABI (hiện tại 1) — kiểm tra lúc bind, lệch là fail-fast. */
    int abiVersion();

    /** Bitmask ISA runtime của máy hiện tại (AVX-512/VNNI/BF16/AVX2/NEON). */
    int detectIsa();

    /**
     * Nạp model theo model-ref. GGUF: đường dẫn file .gguf (fast-fail nếu header
     * sai trong vài ms). Safetensors: id/dir mô hình (Hugging Face hoặc local);
     * engine tham chiếu nhận pseudo-uri như {@code "stub:java"}. Dùng String
     * (không Path) để cross-platform — Windows cấm ':' trong Path.
     * Khi bật speculative trong config thì target = mô hình này, draft lấy từ config.
     */
    void loadModel(String modelRef);

    /**
     * Tiện cho caller đã có {@link Path} tới file model thật — default method
     * giữ nguyên mọi call site hiện có (Path.toString() của file thật luôn là
     * model-ref hợp lệ, kể cả trên Windows).
     */
    default void loadModel(Path modelPath) {
        loadModel(modelPath.toString());
    }

    boolean isLoaded();

    /** Sinh văn bản đồng bộ; trả text (không kèm metadata — dùng {@link #stats()}). */
    String generate(String prompt, GenParams params);

    /**
     * Sinh văn bản stream. Callback nhận từng token ngay khi sinh; trả về session
     * chứa text ghép + cờ huỷ + thống kê.
     */
    StreamSession generateStream(String prompt, GenParams params, TokenCallback callback);

    /** Huỷ hợp tác run đang chạy (idempotent). */
    void cancel();

    /** Snapshot thống kê hiện tại. */
    EngineStats stats();

    @Override
    void close();
}
