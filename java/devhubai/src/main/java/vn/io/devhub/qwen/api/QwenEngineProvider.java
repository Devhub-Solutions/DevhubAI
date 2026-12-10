package vn.io.devhub.qwen.api;



import java.util.ServiceLoader;

/**
 * Provider cho {@link java.util.ServiceLoader}: file
 * {@code META-INF/services/vn.io.devhub.qwen.api.QwenEngineProvider} khai báo
 * implementation (hiện tại: {@code vn.io.devhub.qwen.rust.RustCoreProvider}).
 */
public interface QwenEngineProvider {
    String name();

    QwenEngineSpi create(RustConfig config);

    /** Tìm provider theo tên; ném {@link IllegalStateException} nếu không thấy. */
    static QwenEngineProvider find(String name) {
        return ServiceLoader.load(QwenEngineProvider.class).stream()
                .map(ServiceLoader.Provider::get)
                .filter(p -> p.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Không tìm thấy engine provider \"" + name
                                + "\" — kiểm tra META-INF/services và classpath"));
    }
}
