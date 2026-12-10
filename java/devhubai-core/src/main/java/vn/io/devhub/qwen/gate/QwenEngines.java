package vn.io.devhub.qwen.gate;

import vn.io.devhub.qwen.api.QwenEngineSpi;

/**
 * Nhà máy tiện dụng để tạo engine "đã qua gate" — ĐIỂM GẮP KHUYẾN NGHỊ cho
 * mọi call site muốn gọi xuống Rust core:
 *
 * <pre>
 * QwenEngineSpi engine = QwenEngines.gated(new QwenRustEngine(core, config));
 * </pre>
 *
 * <p>Quy tắc của dự án: <b>không</b> giữ tham chiếu {@code QwenRustEngine} thô
 * ở lớp nghiệp vụ; mọi engine dùng trong code sản xuất đều bọc gate để luật
 * "chỉ xử lý khi đủ bộ nhớ" áp dụng tập trung, không phụ thuộc kỷ luật từng
 * lập trình viên. Provider SPI ({@code RustCoreProvider}) và starter Spring
 * đã tự bọc gate mặc định.</p>
 */
public final class QwenEngines {

    private QwenEngines() {}

    /** Bọc engine bằng gate dùng chung JVM, options từ {@code -Dqwen.gate.*}. */
    public static QwenEngineSpi gated(QwenEngineSpi engine) {
        return new GatedEngine(engine, MemoryGateOptions.fromSystemProperties());
    }

    /** Bọc engine bằng gate dùng chung JVM với options tùy chọn. */
    public static QwenEngineSpi gated(QwenEngineSpi engine, MemoryGateOptions options) {
        return new GatedEngine(engine, options);
    }

    /** Gate dùng chung JVM (điểm cầu duy nhất của slot/permit). */
    public static MemoryGate sharedGate() {
        return MemoryGate.shared();
    }
}
