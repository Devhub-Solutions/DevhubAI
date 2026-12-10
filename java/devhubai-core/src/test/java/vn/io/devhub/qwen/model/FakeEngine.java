package vn.io.devhub.qwen.model;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.StreamSession;
import vn.io.devhub.qwen.api.TokenCallback;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

/** Engine giả cho test {@link QwenRuntime} — không đụng native, chỉ đếm lời gọi. */
final class FakeEngine implements QwenEngineSpi {

    final AtomicInteger loadCalls = new AtomicInteger();
    final AtomicInteger generateCalls = new AtomicInteger();
    final AtomicInteger streamCalls = new AtomicInteger();
    final AtomicInteger closeCalls = new AtomicInteger();
    volatile boolean loaded = false;
    volatile Path lastLoadedPath;

    @Override public String name() { return "fake-engine"; }
    @Override public String version() { return "0.0-test"; }
    @Override public int abiVersion() { return 1; }
    @Override public int detectIsa() { return 0; }

    @Override
    public void loadModel(Path modelPath) {
        loadCalls.incrementAndGet();
        lastLoadedPath = modelPath;
        loaded = true;
    }

    @Override public boolean isLoaded() { return loaded; }

    @Override
    public String generate(String prompt, GenParams params) {
        generateCalls.incrementAndGet();
        return "ok:" + prompt;
    }

    @Override
    public StreamSession generateStream(String prompt, GenParams params, TokenCallback callback) {
        streamCalls.incrementAndGet();
        callback.onToken("f");
        callback.onDone();
        return new StreamSession("f", false, null);
    }

    @Override public void cancel() { /* no-op */ }

    @Override
    public EngineStats stats() {
        return EngineStats.parse("{\"engine\":\"fake\",\"model_loaded\":" + loaded + ",\"model_path\":\"stub\"}");
    }

    @Override
    public void close() {
        closeCalls.incrementAndGet();
        loaded = false;
    }
}
