package vn.io.devhub.qwen.model;

import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.QwenFfmException;
import vn.io.devhub.qwen.gate.MemoryGate;
import vn.io.devhub.qwen.gate.MemoryGateOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kiểm thử {@link QwenRuntime}: lazy (không tạo engine khi build), switch đóng
 * engine cũ TRƯỚC khi nạp model mới (an toàn 4 GB), lazy-load model mặc định
 * ở lần generate đầu, trạng thái lỗi khi chưa chọn model. Gate dùng instance
 * riêng với options lenient — test không phụ thuộc RAM thật của máy.
 */
class QwenRuntimeTest {

    @TempDir
    Path tempDir;

    private Path modelFile;
    private ModelSpec spec100; // model "đã có sẵn" trong cache — không cần mạng

    /** Ghi lại mọi FakeEngine được factory tạo ra, để đếm close từ ngoài. */
    private final List<FakeEngine> created = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        modelFile = tempDir.resolve("fake-model.gguf");
        Files.write(modelFile, new byte[100]);
        spec100 = ModelSpec.builder("fake-100", "fake-model.gguf", "https://invalid.local/x.gguf")
                .sizeBytes(100)
                .build();
        // đặt file đúng bố cục cache → ensureDownloaded sẽ SKIP (READY)
        Files.createDirectories(tempDir.resolve("cache").resolve("fake-100"));
        Files.write(tempDir.resolve("cache").resolve("fake-100").resolve("fake-model.gguf"), new byte[100]);
        created.clear();
    }

    private MemoryGate lenientGate() {
        return MemoryGate.create(MemoryGateOptions.lenient(), () -> Long.MAX_VALUE);
    }

    private ModelManager manager() {
        return new ModelManager(new ModelRepository(tempDir.resolve("cache")));
    }

    /** Factory tạo FakeEngine MỚI mỗi lần (đúng hợp đồng mà engine thật có). */
    private QwenRuntime.EngineFactory fakeFactory() {
        return () -> {
            FakeEngine e = new FakeEngine();
            created.add(e);
            return e;
        };
    }

    // ------------------------------------------------------------ lazy: build không tạo engine

    @Test
    void build_không_tạo_engine_và_không_tải_gì() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(fakeFactory())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();

        assertThat(created).isEmpty();          // lazy: chưa đụng engine
        assertThat(rt.isLoaded()).isFalse();    // chưa nạp model
        assertThat(rt.activePath()).isNull();
        rt.close();
        assertThat(created).isEmpty();
    }

    // ------------------------------------------------------------ switchModel: tạo/nạp/đóng đúng

    @Test
    void switchModel_path_tạo_engine_và_nạp_file_cục_bộ() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(fakeFactory())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();

        rt.switchModel(modelFile);
        assertThat(created).hasSize(1);
        assertThat(created.get(0).loadCalls.get()).isEqualTo(1);
        assertThat(created.get(0).lastLoadedRef).isEqualTo(modelFile.toAbsolutePath().normalize().toString());
        assertThat(rt.isLoaded()).isTrue();
        assertThat(rt.activePath()).isEqualTo(modelFile.toAbsolutePath().normalize());
        assertThat(rt.activeSpec()).isNull(); // file cục bộ không gắn spec

        rt.close();
        assertThat(created.get(0).closeCalls.get()).isEqualTo(1);
    }

    @Test
    void switchModel_hai_lần_thì_engine_cũ_được_đóng() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(fakeFactory())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();

        rt.switchModel(spec100); // cache READY từ setUp
        assertThat(created).hasSize(1);

        rt.switchModel(spec100); // lần 2
        assertThat(created).hasSize(2);
        assertThat(created.get(0).closeCalls.get()).isEqualTo(1); // engine cũ đóng đúng 1 lần
        assertThat(created.get(1).loadCalls.get()).isEqualTo(1);  // engine mới nạp đúng 1 lần

        rt.close();
        assertThat(created.get(1).closeCalls.get()).isEqualTo(1);
    }

    // ------------------------------------------------------------ lazy-load model mặc định

    @Test
    void generate_lazy_nạp_model_mặc_định_ở_lần_dùng_đầu() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(fakeFactory())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .defaultModel(spec100)
                .build();

        String out = rt.generate("chào", GenParams.defaults());
        assertThat(out).isEqualTo("ok:chào");
        assertThat(created).hasSize(1);         // lazy: chỉ tạo ở lần generate đầu
        assertThat(rt.activeSpec()).isEqualTo(spec100);

        rt.generate("lần 2", GenParams.defaults());
        assertThat(created).hasSize(1);         // tái sử dụng engine, không nạp lại

        var session = rt.generateStream("stream", GenParams.defaults(), t -> true);
        assertThat(session.text()).isEqualTo("f");
        rt.close();
    }

    @Test
    void generate_không_có_mặc_định_và_chưa_switch_báo_lỗi_hướng_dẫn() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(fakeFactory())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();

        assertThatThrownBy(() -> rt.generate("x", GenParams.defaults()))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_NOT_LOADED));
        assertThatThrownBy(() -> rt.stats())
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_NOT_LOADED));
        assertThat(created).isEmpty();
    }

    @Test
    void defaultLocal_bỏ_qua_mạng_nạp_file_sẵn() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(fakeFactory())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .defaultLocal(modelFile)
                .build();

        assertThat(rt.generate("a", GenParams.defaults())).isEqualTo("ok:a");
        assertThat(rt.activePath()).isEqualTo(modelFile.toAbsolutePath().normalize());
        assertThat(rt.activeSpec()).isNull();
        rt.close();
    }

    // ------------------------------------------------------------ switch spec đã READY — không chạm mạng

    @Test
    void switchModel_spec_đã_READY_không_chạm_mạng() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(fakeFactory())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();

        rt.switchModel(spec100); // cache READY từ setUp; không có HTTP server nào chạy
        assertThat(rt.activeSpec()).isEqualTo(spec100);
        assertThat(rt.isLoaded()).isTrue();
        assertThat(created).hasSize(1);
        rt.close();
    }

    @Test
    void switchModel_file_cục_bộ_thiếu_báo_ERR_MODEL_NOT_FOUND() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(fakeFactory())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();
        assertThatThrownBy(() -> rt.switchModel(tempDir.resolve("không-có.gguf")))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_NOT_FOUND));
        assertThat(created).isEmpty();
    }

    // ------------------------------------------------------------ factory lỗi → trạng thái sạch

    @Test
    void switchModel_factory_ném_lỗi_thì_trạng_thái_sạch() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(() -> { throw new IllegalStateException("lib không nạp được"); })
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();

        assertThatThrownBy(() -> rt.switchModel(modelFile))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_LOAD_FAILED));
        assertThat(rt.isLoaded()).isFalse();
        assertThat(rt.activePath()).isNull();
        assertThat(created).isEmpty();
    }

    @Test
    void switchModel_load_lỗi_đóng_engine_rác_và_không_giữ_slot() {
        // engine load luôn ném → runtime phải đóng nó lại (trả slot gate)
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .engineFactory(() -> new QwenEngineSpi() {
                    @Override public String name() { return "broken"; }
                    @Override public String version() { return "0"; }
                    @Override public int abiVersion() { return 1; }
                    @Override public int detectIsa() { return 0; }
                    @Override public void loadModel(String modelRef) {
                        throw new QwenFfmException(ErrorCodes.ERR_MODEL_LOAD_FAILED, "GGUF header sai");
                    }
                    @Override public boolean isLoaded() { return false; }
                    @Override public String generate(String prompt, GenParams params) { return ""; }
                    @Override public vn.io.devhub.qwen.api.StreamSession generateStream(
                            String prompt, GenParams params, vn.io.devhub.qwen.api.TokenCallback cb) { return null; }
                    @Override public void cancel() {}
                    @Override public vn.io.devhub.qwen.api.EngineStats stats() { return null; }
                    @Override public void close() {}
                })
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();

        assertThatThrownBy(() -> rt.switchModel(modelFile))
                .isInstanceOf(QwenFfmException.class);
        assertThat(rt.isLoaded()).isFalse();
        assertThat(rt.activePath()).isNull();
    }

    // ------------------------------------------------------------ model ops không cần engine

    @Test
    void models_dùng_được_không_cấu_hình_engine() {
        QwenRuntime rt = QwenRuntime.builder()
                .models(manager())
                .gate(lenientGate())
                .gateOptions(MemoryGateOptions.lenient())
                .build();

        assertThat(rt.models().isDownloaded(spec100)).isTrue();
        assertThat(rt.models().diskUsageBytes()).isEqualTo(100);
        rt.models().delete(spec100);
        assertThat(rt.models().isDownloaded(spec100)).isFalse();
        assertThat(created).isEmpty();
    }
}
