package vn.io.devhub.qwen.rust;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.QwenFfmException;
import vn.io.devhub.qwen.api.RustConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-language conformance: hành vi inference Java ↔ Rust phải giống hệt
 * bộ test Rust (cùng golden, cùng mã lỗi, cùng thứ tự sự kiện stream).
 */
class RustCoreInferenceTest extends NativeLibBase {

    private static final String GOLDEN = "tok core thread safe stream core ffm thread";
    // golden từ bộ test Rust: prompt "hello world", seed 42, max_tokens 8

    private QwenEngineSpi newLoadedEngine() {
        QwenEngineSpi engine = new QwenRustEngine(core,
                RustConfig.builder().forTesting().build());
        engine.loadModel(Path.of("stub:java"));
        return engine;
    }

    @Test
    void generateMatchesRustGoldenByteForByte() {
        try (QwenEngineSpi engine = newLoadedEngine()) {
            String text = engine.generate("hello world",
                    GenParams.builder().seed(42).maxTokens(8).build());
            assertEquals(GOLDEN, text);
            // Determinism: cùng seed → cùng kết quả
            String again = engine.generate("hello world",
                    GenParams.builder().seed(42).maxTokens(8).build());
            assertEquals(GOLDEN, again);
        }
    }

    @Test
    void stopSequenceTruncatesOutputCrossLanguage() {
        // Golden seed 42: "tok core thread ..." — stop "core" phải dừng ở token 1,
        // output không chứa "core", output_tokens đo từ engine == 1 (khớp test Rust).
        try (QwenEngineSpi engine = newLoadedEngine()) {
            EngineStats before = engine.stats();
            String text = engine.generate("hello world", GenParams.builder()
                    .seed(42).maxTokens(8).addStop("core").build());
            assertEquals("tok", text.trim());
            assertFalse(text.contains("core"));
            EngineStats after = engine.stats();
            assertEquals(1, after.outputTokens() - before.outputTokens());
        }
    }

    @Test
    void stopSequenceAppliesInStreamCrossLanguage() {
        try (QwenEngineSpi engine = newLoadedEngine()) {
            GenParams params = GenParams.builder()
                    .seed(42).maxTokens(8).addStop("core").build();
            StringBuilder joined = new StringBuilder();
            var session = engine.generateStream("hello world", params,
                    new vn.io.devhub.qwen.api.TokenCallback() {
                        @Override
                        public boolean onToken(String token) {
                            joined.append(token);
                            return true;
                        }
                    });
            // Nối delta stream khớp byte-for-byte với text đồng bộ (dù delta cuối bị cắt).
            assertEquals(session.text(), joined.toString());
            assertEquals("tok", session.text().trim());
        }
    }

    @Test
    void generateWithoutModelFails() {
        try (QwenEngineSpi engine = new QwenRustEngine(core,
                RustConfig.builder().forTesting().build())) {
            var ex = assertThrows(QwenFfmException.class,
                    () -> engine.generate("xin chào", GenParams.defaults()));
            assertEquals(ErrorCodes.ERR_MODEL_NOT_LOADED, ex.code());
            assertTrue(ex.rustMessage().contains("load model"), ex.rustMessage());
        }
    }

    @Test
    void badGgufHeaderFailsFast() throws Exception {
        Path bad = Files.createTempFile("qrs_java_bad", ".gguf");
        Files.write(bad, "NOT_GGUF".getBytes());
        try (QwenEngineSpi engine = new QwenRustEngine(core,
                RustConfig.builder().forTesting().build())) {
            var ex = assertThrows(QwenFfmException.class, () -> engine.loadModel(bad));
            assertEquals(ErrorCodes.ERR_MODEL_LOAD_FAILED, ex.code());
        } finally {
            Files.deleteIfExists(bad);
        }
    }

    @Test
    void validGgufHeaderLoads() throws Exception {
        Path ok = Files.createTempFile("qrs_java_ok", ".gguf");
        Files.write(ok, new byte[]{'G', 'G', 'U', 'F', 3, 0, 0, 0, 1, 2, 3});
        try (QwenEngineSpi engine = new QwenRustEngine(core,
                RustConfig.builder().forTesting().build())) {
            engine.loadModel(ok);
            EngineStats s = engine.stats();
            assertTrue(s.modelLoaded());
        } finally {
            Files.deleteIfExists(ok);
        }
    }

    @Test
    void streamDeliversTokensStatsAndDone() {
        try (QwenEngineSpi engine = newLoadedEngine()) {
            GenParams params = GenParams.builder().seed(7).maxTokens(6).build();
            AtomicInteger tokens = new AtomicInteger();
            AtomicBoolean gotStats = new AtomicBoolean();
            AtomicBoolean done = new AtomicBoolean();
            var session = engine.generateStream("stream test", params,
                    new vn.io.devhub.qwen.api.TokenCallback() {
                        @Override
                        public boolean onToken(String token) {
                            tokens.incrementAndGet();
                            return true;
                        }

                        @Override
                        public boolean onStats(String statsJson) {
                            gotStats.set(true);
                            return true;
                        }

                        @Override
                        public void onDone() {
                            done.set(true);
                        }
                    });
            assertEquals(6, tokens.get());
            assertTrue(gotStats.get());
            assertTrue(done.get());
            assertFalse(session.cancelled());
            assertNotNull(session.stats());
            assertEquals(6, session.text().trim().split(" ").length);
            // Cross-check conformance: stream text == generate text (cùng seed)
            assertEquals(engine.generate("stream test", params), session.text());
        }
    }

    @Test
    void callbackReturnFalseCancelsStream() {
        try (QwenEngineSpi engine = newLoadedEngine()) {
            AtomicInteger tokens = new AtomicInteger();
            var session = engine.generateStream("cancel me",
                    GenParams.builder().seed(7).maxTokens(20).build(),
                    new vn.io.devhub.qwen.api.TokenCallback() {
                        @Override
                        public boolean onToken(String token) {
                            return tokens.incrementAndGet() < 3; // dừng sau token thứ 3
                        }
                    });
            assertEquals(3, tokens.get());
            assertTrue(session.cancelled());
            assertEquals(3, session.text().trim().split(" ").length);
            assertNotNull(session.stats());
        }
    }

    @Test
    void cancelFromOtherThreadInterruptsStream() throws Exception {
        try (QwenEngineSpi engine = new QwenRustEngine(core, RustConfig.builder()
                .engine("reference").sim(0, 25, 50).build())) {
            engine.loadModel(Path.of("stub:java"));
            AtomicInteger tokens = new AtomicInteger();
            Thread worker = new Thread(() -> {
                try {
                    engine.generateStream("long running",
                            GenParams.builder().seed(9).maxTokens(50).build(),
                            token -> true);
                } catch (QwenFfmException e) {
                    // mong đợi ERR_CANCELLED — kiểm tra bên dưới qua stats
                }
            });
            worker.start();
            Thread.sleep(30);
            engine.cancel();
            worker.join(5000);
            EngineStats s = engine.stats();
            assertTrue(s.cancelledRuns() >= 1, "cancelled_runs phải tăng: " + s.summary());
        }
    }

    @Test
    void secondRunWhileBusyMapsToBusyError() throws Exception {
        try (QwenEngineSpi engine = new QwenRustEngine(core, RustConfig.builder()
                .engine("reference").sim(0, 15, 20).build())) {
            engine.loadModel(Path.of("stub:java"));
            Thread worker = new Thread(() -> engine.generate("slow run",
                    GenParams.builder().seed(1).maxTokens(20).build()));
            worker.start();
            Thread.sleep(15);
            var ex = assertThrows(QwenFfmException.class,
                    () -> engine.generate("second", GenParams.defaults()));
            assertEquals(ErrorCodes.ERR_BUSY, ex.code());
            assertTrue(ex.isBusy());
            worker.join(10000);
            // Sau khi run đầu kết thúc, engine dùng lại được ngay
            assertFalse(engine.generate("third", GenParams.defaults()).isEmpty());
        }
    }

    @Test
    void statsExposeHandleAbiIsaAndThroughput() {
        try (QwenEngineSpi engine = newLoadedEngine()) {
            engine.generate("đo thống kê", GenParams.builder().seed(3).maxTokens(4).build());
            EngineStats s = engine.stats();
            assertTrue(s.handle() > 0);
            assertEquals(1, s.abiVersion());
            assertEquals("reference", s.engine());
            assertTrue(s.runs() >= 1);
            assertEquals(4, s.outputTokens());
            assertFalse(s.isa().isEmpty());
            assertTrue(s.registryActive() >= 1);
            assertTrue(s.lastTtftMs() >= 0.0);
        }
    }

    @Test
    void utf8VietnamesePromptRoundTrip() {
        try (QwenEngineSpi engine = newLoadedEngine()) {
            String text = engine.generate("Kiến trúc Java với tiếng Việt 🇻🇳",
                    GenParams.builder().seed(1).maxTokens(4).build());
            assertFalse(text.isEmpty());
        }
    }
}
