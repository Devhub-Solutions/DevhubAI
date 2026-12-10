package vn.io.devhub.qwen.model;

/**
 * Callback tiến trình tải model — API ổn định cho UI/log/health-check.
 * Các phương thức đều là default nên implementer chỉ cần ghi đè cái cần.
 *
 * <pre>
 * ModelManager models = ModelManager.withDefaults();
 * models.ensureDownloaded(ModelCatalog.QWEN3_1_7B_Q4_K_M, new DownloadProgress() {
 *     &#64;Override public void onProgress(long done, long total) {
 *         log.info("tải {} / {} MB ({}%)", done >> 20, total >> 20, total > 0 ? done * 100 / total : 0);
 *     }
 *     &#64;Override public void onPhase(Phase p, String detail) { log.info("{} — {}", p, detail); }
 * });
 * </pre>
 *
 * <p>Thread: các callback được gọi từ thread tải; không nên làm nặng (log đợi
 * được, còn update UI nên forward sang executor riêng).</p>
 */
public interface DownloadProgress {

    enum Phase {
        /** Đang kết nối tới nguồn (gửi request, chờ response). */
        CONNECTING,
        /** Đang tải bytes (kèm % nếu tổng dung lượng biết trước). */
        DOWNLOADING,
        /** Đang xác minh SHA-256 / kích thước sau khi tải xong. */
        VERIFYING,
        /** Model đã sẵn sàng ở cache cục bộ. */
        COMPLETED,
        /** Bỏ qua tải vì file đã READY trong cache (laziness hoạt động đúng). */
        SKIPPED
    }

    /** Gọi khi bước sang phase mới; {@code detail} là mô tả ngắn (URL, lý do…). */
    default void onPhase(Phase phase, String detail) {}

    /**
     * Gọi định kỳ khi đang tải. {@code bytesTotal} = -1 nếu server không công
     * bố Content-Length (trường hợp này % không tính được).
     */
    void onProgress(long bytesDone, long bytesTotal);

    /** Gọi khi một lần thử tải lỗi và sẽ thử lại (thử {@code attempt}/max, tiếp tục resume). */
    default void onRetry(int attempt, int maxAttempts, String reason) {}

    /** Callback không làm gì — dùng khi không quan tâm tiến trình. */
    static DownloadProgress none() {
        return (done, total) -> {};
    }

    /** In tiến trình ra stdout — dùng cho CLI demo. */
    static DownloadProgress toConsole() {
        return new DownloadProgress() {
            private long lastPercent = -1;
            private boolean progressVisible = false;

            @Override public void onPhase(Phase phase, String detail) {
                if (progressVisible) System.out.println(); // thoát khỏi dòng \r progress
                progressVisible = false;
                System.out.println("[model] " + phase + (detail == null || detail.isBlank() ? "" : " — " + detail));
                lastPercent = -1;
            }
            @Override public void onProgress(long done, long total) {
                if (total <= 0) {
                    System.out.printf("\r[model] %d MB...      ", done >> 20);
                    progressVisible = true;
                    return;
                }
                long percent = done * 100 / total;
                if (percent != lastPercent && percent % 5 == 0) { // in mỗi 5% để không spam
                    System.out.printf("\r[model] %3d%% (%d / %d MB)   ", percent, done >> 20, total >> 20);
                    progressVisible = true;
                    lastPercent = percent;
                }
            }
            @Override public void onRetry(int attempt, int maxAttempts, String reason) {
                if (progressVisible) System.out.println();
                progressVisible = false;
                System.out.println("[model] thử lại " + attempt + "/" + maxAttempts + ": " + reason);
            }
        };
    }
}
