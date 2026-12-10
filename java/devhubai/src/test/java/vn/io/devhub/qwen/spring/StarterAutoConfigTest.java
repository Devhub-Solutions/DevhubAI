package vn.io.devhub.qwen.spring;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.rust.QwenRustEngine;
import vn.io.devhub.qwen.rust.QwenRustCore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Auto-configuration test: khởi tạo bean qua ApplicationContextRunner với
 * thư viện thật (QRS_LIB_PATH); model stub để không cần GGUF.
 */
class StarterAutoConfigTest {

    static QwenRustCore core;
    static boolean libAvailable;

    @BeforeAll
    static void checkLib() {
        String env = System.getenv("QRS_LIB_PATH");
        libAvailable = env != null && !env.isBlank() && Files.exists(Path.of(env.trim()));
        if (libAvailable) {
            core = QwenRustCore.load(Path.of(env.trim()));
        }
        // JVM gộp: MemoryGate.shared() có thể đã được init (reserve mặc định 512MB)
        // bởi test class khác chạy trước (SpiDiscovery/QwenRuntime…) — first-write-wins
        // sẽ bỏ qua ngưỡng 0 của test này → runner macOS available thấp sẽ fail ERR_MEM_GATE.
        // Reset để configureShared(ngưỡng 0) dưới đây có hiệu lực (test-only).
        vn.io.devhub.qwen.gate.MemoryGate.resetSharedForTesting();
        org.junit.jupiter.api.Assumptions.assumeTrue(libAvailable, "QRS_LIB_PATH thiếu — SKIP");
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(QwenRustAutoConfiguration.class));

    @Test
    void contextStartsAndBeansWork() {
        runner.withPropertyValues(
                        "qwen.rust.engine=reference",
                        "qwen.rust.model-path=stub:starter",
                        "qwen.rust.sim-ttft-ms=0",
                        "qwen.rust.sim-token-delay-ms=0",
                        // Ngưỡng gate = 0: test KHÔNG phụ thuộc RAM host (runner CI
                        // macOS báo available rất thấp). Gate vẫn chạy qua đúng
                        // code path — luật RAM thật được test trong MemoryGateTest
                        // bằng FakeProbe (deterministic, không lệch host).
                        "qwen.rust.gate.reserve-mb=0",
                        "qwen.rust.gate.min-free-run-mb=0"
                )
                // Bean QwenRustCore được tạo bởi auto-config; để test dùng env var:
                .run(context -> {
                    assertThat(context).hasSingleBean(QwenEngineSpi.class);
                    assertThat(context).hasSingleBean(QwenChatModel.class);
                    assertThat(context).hasSingleBean(QwenEngineHealthIndicator.class);

                    QwenChatModel chat = context.getBean(QwenChatModel.class);
                    String answer = chat.chat("Kiểm tra starter",
                            GenParams.builder().maxTokens(4).seed(7).build());
                    assertThat(answer).isNotEmpty();

                    EngineStats s = chat.stats();
                    assertThat(s.modelLoaded()).isTrue();
                    assertThat(s.runs()).isGreaterThanOrEqualTo(1);

                    var health = context.getBean(QwenEngineHealthIndicator.class).health();
                    assertThat(health.getStatus().getCode()).isEqualTo("UP");
                    assertThat(health.getDetails()).containsEntry("modelLoaded", true);
                });
    }

    @Test
    void disabledPropertyRemovesBeans() {
        runner.withPropertyValues("qwen.rust.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(QwenEngineSpi.class);
                    assertThat(context).doesNotHaveBean(QwenChatModel.class);
                });
    }

    @Test
    void customEngineBeanWins() {
        runner.withPropertyValues("qwen.rust.enabled=false")
                .withBean(QwenEngineSpi.class, () -> {
                    return new QwenRustEngine(core, RustConfig.builder().forTesting().build());
                })
                .run(context -> {
                    // user-defined engine bean tồn tại, nhưng auto-config bị tắt →
                    // không bean QwenChatModel nào được tạo từ auto-config
                    assertThat(context).hasBean("qwenEngineSpi");
                });
    }
}
