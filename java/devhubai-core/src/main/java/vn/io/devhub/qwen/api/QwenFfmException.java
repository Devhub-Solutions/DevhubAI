package vn.io.devhub.qwen.api;

/**
 * Ngoại lệ ánh xạ từ mã lỗi của Rust core. {@link #code} luôn là một giá trị
 * của {@link ErrorCodes}; {@link #rustMessage} là thông điệp gốc đọc qua
 * {@code qrs_last_error} (TLS của thread gọi).
 */
public class QwenFfmException extends RuntimeException {
    private final int code;
    private final String rustMessage;

    public QwenFfmException(int code, String rustMessage) {
        super(ErrorCodes.name(code) + " (" + code + "): "
                + (rustMessage == null || rustMessage.isBlank() ? "<không có thông điệp từ Rust>" : rustMessage));
        this.code = code;
        this.rustMessage = rustMessage == null ? "" : rustMessage;
    }

    public QwenFfmException(int code, String rustMessage, Throwable cause) {
        super(ErrorCodes.name(code) + " (" + code + "): " + rustMessage, cause);
        this.code = code;
        this.rustMessage = rustMessage == null ? "" : rustMessage;
    }

    public int code() {
        return code;
    }

    /** Thông điệp gốc từ Rust core (đã đọc qua TLS ngay sau lời gọi lỗi). */
    public String rustMessage() {
        return rustMessage;
    }

    /** Tiện ích phân loại: run bị huỷ là kịch bản hợp lệ, không phải lỗi hệ thống. */
    public boolean isCancelled() {
        return code == ErrorCodes.ERR_CANCELLED;
    }

    /** Tiện ích phân loại: engine đang bận (một engine = một run đồng thời). */
    public boolean isBusy() {
        return code == ErrorCodes.ERR_BUSY;
    }

    /** Tiện ích phân loại: gate bộ nhớ từ chối vì RAM khả dụng không đủ. */
    public boolean isMemoryDenied() {
        return code == ErrorCodes.ERR_MEM_GATE;
    }

    /** Tiện ích phân loại: gate bộ nhớ quá hạn chờ slot/lượt run. */
    public boolean isGateTimeout() {
        return code == ErrorCodes.ERR_GATE_TIMEOUT;
    }

    /** Tiện ích phân loại: lỗi sinh ra từ gate phía Java (không phải ABI Rust). */
    public boolean isGateError() {
        return ErrorCodes.isJavaSideGateCode(code);
    }
}
