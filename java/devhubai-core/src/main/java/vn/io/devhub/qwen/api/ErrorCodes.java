package vn.io.devhub.qwen.api;

/**
 * Mã lỗi chuẩn của ABI v1 (khớp 1-1 với {@code error::codes} phía Rust).
 * Giá trị âm; không bao giờ đổi khi ABI version giữ nguyên.
 *
 * <p>Dải {@code -1001} trở đi là <b>mã phía Java</b> do gate bộ nhớ sinh ra
 * ({@code vn.io.devhub.qwen.gate}) — không bao giờ trả từ ABI Rust, chỉ để
 * nghiệp vụ phân loại lỗi với thông điệp nhất quán.</p>
 */
public final class ErrorCodes {
    public static final int OK = 0;
    public static final int ERR_NULL_ARG = -1;
    public static final int ERR_BAD_UTF8 = -2;
    public static final int ERR_BAD_JSON = -3;
    public static final int ERR_CONFIG_INVALID = -4;
    public static final int ERR_STALE_HANDLE = -5;
    public static final int ERR_MODEL_NOT_LOADED = -6;
    public static final int ERR_MODEL_LOAD_FAILED = -7;
    public static final int ERR_GENERATION_FAILED = -8;
    public static final int ERR_BUFFER_TOO_SMALL = -9;
    public static final int ERR_BUSY = -10;
    public static final int ERR_CANCELLED = -11;
    public static final int ERR_ENGINE_INTERNAL = -12;

    // ---- dải mã gate phía Java (không thuộc ABI, xem javadoc lớp) ----
    /** Gate bộ nhớ: RAM khả dụng không đủ để nạp model / chạy run. */
    public static final int ERR_MEM_GATE = -1001;
    /** Gate bộ nhớ: quá hạn chờ slot model hoặc lượt run (busy quá lâu). */
    public static final int ERR_GATE_TIMEOUT = -1002;
    /** Model manager: lỗi tải model (mạng/HTTP/đứt kết nối sau các lần thử lại). */
    public static final int ERR_MODEL_DOWNLOAD = -1003;
    /** Model manager: checksum SHA-256/size không khớp nguồn công bố. */
    public static final int ERR_MODEL_VERIFY = -1004;
    /** Model manager: model id không có trong catalog / file cục bộ không tồn tại. */
    public static final int ERR_MODEL_NOT_FOUND = -1005;

    private ErrorCodes() {}

    /** Mã thuộc dải gate phía Java (không bao giờ đến từ ABI Rust). */
    public static boolean isJavaSideGateCode(int code) {
        return code == ERR_MEM_GATE || code == ERR_GATE_TIMEOUT;
    }

    /** Mã thuộc dải model manager phía Java (không bao giờ đến từ ABI Rust). */
    public static boolean isJavaSideModelCode(int code) {
        return code == ERR_MODEL_DOWNLOAD || code == ERR_MODEL_VERIFY || code == ERR_MODEL_NOT_FOUND;
    }

    /** Mã thuộc mọi dải lỗi sinh phía Java (gate hoặc model manager). */
    public static boolean isJavaSideCode(int code) {
        return isJavaSideGateCode(code) || isJavaSideModelCode(code);
    }

    /** Tên không đổi của mã lỗi (khớp {@code code_name} phía Rust). */
    public static String name(int code) {
        return switch (code) {
            case OK -> "OK";
            case ERR_NULL_ARG -> "ERR_NULL_ARG";
            case ERR_BAD_UTF8 -> "ERR_BAD_UTF8";
            case ERR_BAD_JSON -> "ERR_BAD_JSON";
            case ERR_CONFIG_INVALID -> "ERR_CONFIG_INVALID";
            case ERR_STALE_HANDLE -> "ERR_STALE_HANDLE";
            case ERR_MODEL_NOT_LOADED -> "ERR_MODEL_NOT_LOADED";
            case ERR_MODEL_LOAD_FAILED -> "ERR_MODEL_LOAD_FAILED";
            case ERR_GENERATION_FAILED -> "ERR_GENERATION_FAILED";
            case ERR_BUFFER_TOO_SMALL -> "ERR_BUFFER_TOO_SMALL";
            case ERR_BUSY -> "ERR_BUSY";
            case ERR_CANCELLED -> "ERR_CANCELLED";
            case ERR_ENGINE_INTERNAL -> "ERR_ENGINE_INTERNAL";
            case ERR_MEM_GATE -> "ERR_MEM_GATE";
            case ERR_GATE_TIMEOUT -> "ERR_GATE_TIMEOUT";
            case ERR_MODEL_DOWNLOAD -> "ERR_MODEL_DOWNLOAD";
            case ERR_MODEL_VERIFY -> "ERR_MODEL_VERIFY";
            case ERR_MODEL_NOT_FOUND -> "ERR_MODEL_NOT_FOUND";
            default -> "UNKNOWN(" + code + ")";
        };
    }
}
