package vn.io.devhub.qwen.rust;

import vn.io.devhub.qwen.api.QwenEngineProvider;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.gate.GatedEngine;
import vn.io.devhub.qwen.gate.MemoryGateOptions;

/**
 * Provider khai báo qua ServiceLoader — dùng {@link QwenEngineProvider#find(String)}
 * với tên "qwen-rust-core", hoặc load trực tiếp.
 *
 * <p>Engine trả về đã được bọc {@link GatedEngine} (gate bộ nhớ dùng chung
 * JVM) — mọi call site lấy engine qua đường SPI đều tự chịu luật "chỉ xử lý
 * khi đủ bộ nhớ" mà không cần code thêm. Tắt bằng
 * {@code -Dqwen.gate.enabled=false}; chỉnh ngưỡng bằng {@code qwen.gate.*}
 * (xem {@link MemoryGateOptions#fromSystemProperties()}).</p>
 */
public final class RustCoreProvider implements QwenEngineProvider {

    @Override
    public String name() {
        return QwenRustEngine.NAME;
    }

    @Override
    public QwenEngineSpi create(RustConfig config) {
        QwenRustCore core = QwenRustCore.loadDefault();
        return new GatedEngine(new QwenRustEngine(core, config), MemoryGateOptions.fromSystemProperties());
    }
}
