package vn.io.devhub.qwen.api;

/**
 * Kết quả một phiên stream: văn bản đã ghép từ token, cờ huỷ và thống kê cuối run.
 */
public final class StreamSession {
    private final String text;
    private final boolean cancelled;
    private final EngineStats stats;

    public StreamSession(String text, boolean cancelled, EngineStats stats) {
        this.text = text;
        this.cancelled = cancelled;
        this.stats = stats;
    }

    /** Văn bản ghép từ toàn bộ token nhận được (kể cả run bị huỷ giữa chừng). */
    public String text() {
        return text;
    }

    /** true nếu run bị huỷ giữa chừng (callback trả false hoặc {@code cancel()}). */
    public boolean cancelled() {
        return cancelled;
    }

    /** Thống kê cuối run (null nếu stream lỗi trước khi nhận STATS). */
    public EngineStats stats() {
        return stats;
    }
}
