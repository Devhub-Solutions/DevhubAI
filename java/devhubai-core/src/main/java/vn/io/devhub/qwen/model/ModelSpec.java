package vn.io.devhub.qwen.model;

import java.util.List;
import java.util.Objects;

/**
 * Khai báo MỘT model có thể tải về — dữ liệu thuần, không có I/O, không có
 * trạng thái. Model KHÔNG được đóng gói vào thư viện/package Maven: thư viện
 * chỉ mang {@code ModelSpec} (vài trăm byte metadata), weights nằm ngoài
 * package và được {@link ModelManager} tải về đúng một lần vào thư mục cache
 * cục bộ, sau đó mọi lần import/khởi động đều nạp từ đường dẫn cục bộ —
 * không bao giờ tự tải lại khi import thư viện.
 *
 * <p>Mọi field đều bất biến; dùng {@link Builder} để tạo {@code ModelSpec}
 * riêng (model nội bộ của doanh nghiệp, mirror nội bộ, model đã cache sẵn
 * ở máy chủ NAS/S3…).</p>
 *
 * <p>Tính toàn vẹn: khi {@code sizeBytes} &gt; 0 thì file tải về phải khớp
 * số byte công bố; khi {@code sha256Hex} khác null thì sau khi tải xong
 * bắt buộc xác minh SHA-256, lệch là xoá file và báo lỗi
 * {@code ERR_MODEL_VERIFY} — không bao giờ nạp file nghi ngờ hỏng.</p>
 */
public final class ModelSpec {

    private final String id;
    private final String displayName;
    private final String fileName;
    private final String url;
    private final List<String> mirrors;
    private final long sizeBytes;      // 0 = chưa công bố (bỏ qua kiểm tra size)
    private final String sha256Hex;    // null = chưa công bố (bỏ qua xác minh hash)
    private final String description;

    private ModelSpec(Builder b) {
        this.id = b.id;
        this.displayName = b.displayName;
        this.fileName = b.fileName;
        this.url = b.url;
        this.mirrors = List.copyOf(b.mirrors);
        this.sizeBytes = b.sizeBytes;
        this.sha256Hex = b.sha256Hex;
        this.description = b.description;
    }

    public static Builder builder(String id, String fileName, String url) {
        return new Builder(id, fileName, url);
    }

    /** Id duy nhất dùng trong catalog/CLI/cấu hình, ví dụ {@code "qwen3-1.7b-q4km"}. */
    public String id() { return id; }

    /** Tên hiển thị thân thiện, ví dụ {@code "Qwen3 1.7B (Q4_K_M)"}. */
    public String displayName() { return displayName == null || displayName.isBlank() ? fileName : displayName; }

    /** Tên file GGUF trên đĩa (đặt trong thư mục con {@code <modelDir>/<id>/}). */
    public String fileName() { return fileName; }

    /** URL tải chính (Hugging Face resolve hoặc mirror nội bộ). */
    public String url() { return url; }

    /** Các URL dự phòng, thử lần lượt khi URL chính lỗi. */
    public List<String> mirrors() { return mirrors; }

    /** Kích thước công bố (byte); 0 = chưa biết, bỏ qua kiểm tra size. */
    public long sizeBytes() { return sizeBytes; }

    /** SHA-256 hex (64 ký tự, chữ thường) công bố; null = bỏ qua xác minh hash. */
    public String sha256Hex() { return sha256Hex; }

    /** Mô tả ngắn (hiện ở {@code ModelCli list}). */
    public String description() { return description == null ? "" : description; }

    @Override public boolean equals(Object o) {
        return o instanceof ModelSpec s && id.equals(s.id);
    }
    @Override public int hashCode() { return id.hashCode(); }
    @Override public String toString() {
        return "ModelSpec[" + id + ", " + fileName + ", " + sizeBytes + " B]";
    }

    public static final class Builder {
        private final String id;
        private final String fileName;
        private final String url;
        private String displayName;
        private List<String> mirrors = List.of();
        private long sizeBytes;
        private String sha256Hex;
        private String description;

        private Builder(String id, String fileName, String url) {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("id không được rỗng");
            if (fileName == null || fileName.isBlank()) throw new IllegalArgumentException("fileName không được rỗng");
            if (id.contains("/") || id.contains("\\") || id.contains("..")) {
                throw new IllegalArgumentException("id chỉ là tên thư mục an toàn, không chứa ký tự đường dẫn: " + id);
            }
            this.id = id.trim();
            this.fileName = fileName.trim();
            this.url = url == null || url.isBlank() ? "" : url.trim();
        }

        public Builder displayName(String v) { this.displayName = v; return this; }
        public Builder mirrors(List<String> v) { this.mirrors = v == null ? List.of() : v; return this; }
        public Builder sizeBytes(long v) { this.sizeBytes = Math.max(0, v); return this; }
        public Builder sha256Hex(String v) { this.sha256Hex = v == null || v.isBlank() ? null : v.trim().toLowerCase(); return this; }
        public Builder description(String v) { this.description = v; return this; }

        public ModelSpec build() {
            if (url.isEmpty()) throw new IllegalArgumentException("url tải chính không được rỗng cho " + id);
            if (sha256Hex != null && !sha256Hex.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("sha256Hex phải là 64 ký tự hex: " + sha256Hex);
            }
            return new ModelSpec(this);
        }
    }
}
