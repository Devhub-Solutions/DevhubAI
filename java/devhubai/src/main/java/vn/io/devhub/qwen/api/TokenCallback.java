package vn.io.devhub.qwen.api;

/**
 * Callback nhận token stream từ Rust core (qua FFM upcall).
 *
 * <p>Cam kết bộ nhớ: chuỗi token được <b>copy ngay</b> trong upcall trước khi
 * Rust tiếp tục chạy — phía Java không giữ con trỏ native nào.</p>
 *
 * <p>Trả {@code false} từ {@link #onToken(String)} = yêu cầu huỷ hợp tác:
 * Rust dừng sinh token và trả {@link ErrorCodes#ERR_CANCELLED}.</p>
 */
@FunctionalInterface
public interface TokenCallback {
    /** @return true để tiếp tục stream, false để huỷ. */
    boolean onToken(String token);

    /** Nhận JSON thống kê tổng kết cuối run (trước {@link #onDone()}). */
    default boolean onStats(String statsJson) {
        return true;
    }

    /** Báo hiệu stream kết thúc (luôn được phát, kể cả khi huỷ). */
    default void onDone() {}
}
