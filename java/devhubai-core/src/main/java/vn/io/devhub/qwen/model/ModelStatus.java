package vn.io.devhub.qwen.model;

/**
 * Trạng thái của một model trong cache cục bộ (dựa trên file trên đĩa, không
 * có trạng thái trong bộ nhớ — quan sát từ tiến trình nào cũng nhất quán):
 * <ul>
 *   <li>{@link #NOT_DOWNLOADED} — chưa có file model trên đĩa;</li>
 *   <li>{@link #PARTIAL} — có file tạm {@code .part} hoặc file cuối tồn tại
 *       nhưng kích thước lệch so với công bố (tải dở/ hỏng);</li>
 *   <li>{@link #READY} — file cuối tồn tại và khớp kích thước công bố
 *       (hoặc catalog không công bố size) → dùng được ngay, không tải lại.</li>
 * </ul>
 */
public enum ModelStatus {
    NOT_DOWNLOADED,
    PARTIAL,
    READY;

    /** Model dùng được ngay không cần tải. */
    public boolean isReady() {
        return this == READY;
    }
}
