package vn.io.devhub.qwen.spring;

import vn.io.devhub.qwen.api.QwenEngineProvider;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.gate.GatedEngine;
import vn.io.devhub.qwen.gate.MemoryGate;
import vn.io.devhub.qwen.gate.MemoryGateOptions;
import vn.io.devhub.qwen.model.ModelManager;
import vn.io.devhub.qwen.model.ModelRepository;
import vn.io.devhub.qwen.rust.QwenRustCore;
import vn.io.devhub.qwen.rust.QwenRustEngine;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Auto-configuration: cấp bean {@link QwenEngineSpi} (Rust core), {@link QwenChatModel}
 * và (khi actuator có trên classpath) {@link QwenEngineHealthIndicator}.
 *
 * <pre>
 * try-with-resources không áp dụng cho bean Spring — vòng lifecycle do container
 * quản lý; destroy() của bean đóng engine. Bean được khai báo qua method
 * destroyMethod="close" để Spring tự gọi close() lúc shutdown.
 * </pre>
 *
 * <p>Mặc định engine bean được bọc {@link GatedEngine}: mọi nơi inject
 * {@code QwenEngineSpi}/ {@link QwenChatModel} gọi generate/loadModel đều tự
 * chịu luật "chỉ xử lý khi đủ bộ nhớ" của gate dùng chung JVM — cấu hình qua
 * {@code qwen.rust.gate.*} (xem {@link QwenRustProperties.Gate}). Tắt bằng
 * {@code qwen.rust.gate.enabled=false}.</p>
 */
@AutoConfiguration
@EnableConfigurationProperties(QwenRustProperties.class)
@ConditionalOnProperty(prefix = "qwen.rust", name = "enabled", havingValue = "true", matchIfMissing = true)
public class QwenRustAutoConfiguration {

    /**
     * Bean quản lý vòng đời model — tạo bean KHÔNG có I/O nào (không mạng,
     * không tải model): chỉ giữ cấu hình thư mục cache. Tải thật sự chỉ xảy
     * ra khi {@code qwen.rust.model-id} được đặt và model thiếu trong cache
     * (và {@code auto-download=true}), hoặc khi ứng dụng gọi tường minh
     * {@code ensureDownloaded/download} (vd. từ REST controller tải model).
     */
    @Bean
    @ConditionalOnMissingBean
    public ModelManager qwenModelManager(QwenRustProperties props) {
        String dir = props.getModelDir();
        if (dir != null && !dir.isBlank()) {
            return new ModelManager(new ModelRepository(Path.of(dir.trim())));
        }
        return ModelManager.withDefaults();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(QwenRustCore.class)
    public QwenRustCore qwenRustCore(QwenRustProperties props) {
        String lib = props.getLibraryPath();
        if (lib != null && !lib.isBlank()) {
            return QwenRustCore.load(Path.of(lib.trim()));
        }
        return QwenRustCore.loadDefault();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(QwenEngineSpi.class)
    public QwenEngineSpi qwenEngine(QwenRustCore core, QwenRustProperties props, ModelManager modelManager) {
        RustConfig.Builder builder = RustConfig.builder()
                .engine(props.getEngine())
                .nThreads(props.getNThreads())
                .contextLen(props.getContextLen())
                .prefillBatch(props.getPrefillBatch())
                .scheduler(props.getScheduler())
                .warmupTokens(props.getWarmupTokens())
                .tokenizerDir(props.getTokenizerDir())
                .enableThinking(props.isEnableThinking())
                .isqKind(props.getIsqKind())
                .speculative(props.getSpeculative().isEnabled(),
                        props.getSpeculative().getDraftPath())
                .speculativeTopK(props.getSpeculative().getTopK())
                .speculativeMaxSeq(props.getSpeculative().getMaxSeq());
        QwenEngineSpi engine = new QwenRustEngine(core, builder.build());

        QwenRustProperties.Gate gateProps = props.getGate();
        if (gateProps.isEnabled()) {
            MemoryGateOptions options = gateOptions(gateProps, props);
            // cấu hình gate dùng chung JVM TRƯỚC khi loadModel; first-write-wins
            MemoryGate.configureShared(options);
            engine = new GatedEngine(engine, options);
        }

        String modelPath = resolveModelPath(props, modelManager);
        if (modelPath != null && !modelPath.isBlank()) {
            // loadModel(String): "stub:*" KHÔNG phải đường dẫn thật — không được bọc
            // Path.of() vì Windows ném InvalidPathException với ký tự ':'
            engine.loadModel(modelPath.trim());
        }
        return engine;
    }

    /**
     * Phân giải đường dẫn model nạp lúc khởi động:
     * <ol>
     *   <li>{@code qwen.rust.model-path} đặt → dùng file cục bộ tuỳ ý (không qua catalog);</li>
     *   <li>{@code qwen.rust.model-id} đặt → qua ModelManager: READY là dùng
     *       ngay từ cache (không tải lại khi restart); thiếu + auto-download →
     *       tải (kèm xác minh checksum); thiếu + không auto-download → fail
     *       fast với hướng dẫn rõ (tải trước bằng CLI {@code ModelCli download
     *       --id ...} hoặc bật {@code qwen.rust.auto-download=true}).</li>
     * </ol>
     */
    private static String resolveModelPath(QwenRustProperties props, ModelManager models) {
        if (props.getModelPath() != null && !props.getModelPath().isBlank()) {
            return props.getModelPath().trim();
        }
        String id = props.getModelId();
        if (id == null || id.isBlank()) {
            return null; // không nạp model lúc khởi động — gọi loadModel()/switchModel sau
        }
        var spec = vn.io.devhub.qwen.model.ModelCatalog.byId(id);
        if (models.isDownloaded(spec)) {
            return models.localPath(spec).toString(); // READY: nạp từ đĩa, KHÔNG tải lại
        }
        if (props.isAutoDownload()) {
            return models.ensureDownloaded(spec,
                    vn.io.devhub.qwen.model.DownloadProgress.toConsole()).toString();
        }
        throw new IllegalStateException(String.format(
                "Model \"%s\" chưa có trong cache (%s). Chọn một trong:\n"
                        + "  1) tải trước bằng ModelCli: download --id %s\n"
                        + "  2) đặt qwen.rust.auto-download=true để tự tải khi khởi động\n"
                        + "  3) đặt qwen.rust.model-path=/đường/dẫn/file.gguf nếu đã có model riêng",
                id, models.repository().root(), id));
    }

    private static MemoryGateOptions gateOptions(QwenRustProperties.Gate g, QwenRustProperties props) {
        MemoryGateOptions.Builder b = MemoryGateOptions.builder()
                .maxConcurrentRuns(g.getMaxRuns())
                .maxLoadedModels(g.getMaxModels())
                .minFreeBytesToRun(g.getMinFreeRunMb() << 20)
                .waitTimeoutMs(g.getWaitTimeoutMs());
        if (g.getReserveMb() >= 0) {
            b.reserveBytes(g.getReserveMb() << 20).autoReserve(false);
        } else {
            b.autoReserve(true); // suy theo kích thước model thật (mốc đo 0.6B/1.7B)
        }
        long modelSizeBytes = g.getModelSizeMb() > 0 ? g.getModelSizeMb() << 20 : 0;
        if (modelSizeBytes == 0 && props.getModelPath() != null && !props.getModelPath().isBlank()) {
            try {
                modelSizeBytes = Files.size(Path.of(props.getModelPath().trim()));
            } catch (Exception ignored) {
                // path stub:/không tồn tại → 0, gate sẽ dùng reserve mặc định
            }
        }
        b.modelSizeBytes(modelSizeBytes);
        return b.build();
    }

    @Bean
    @ConditionalOnMissingBean
    public QwenChatModel qwenChatModel(QwenEngineSpi engine) {
        return new QwenChatModel(engine);
    }

    @Bean
    @ConditionalOnMissingBean
    public QwenEngineHealthIndicator qwenEngineHealthIndicator(QwenEngineSpi engine) {
        return new QwenEngineHealthIndicator(engine);
    }
}
