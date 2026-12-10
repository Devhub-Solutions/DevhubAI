package vn.io.devhub.qwen.gate;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.StreamSession;
import vn.io.devhub.qwen.api.TokenCallback;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

/** Engine giả cho test gate — không đụng native, chỉ đếm lời gọi. */
class FakeEngine implements QwenEngineSpi {

    final AtomicLong loadCalls = new AtomicLong();
    final AtomicLong generateCalls = new AtomicLong();
    final AtomicLong streamCalls = new AtomicLong();
    final AtomicLong closeCalls = new AtomicLong();
    volatile long generateSleepMs = 0;
    volatile boolean loaded = false;

    @Override public String name() { return "fake-engine"; }
    @Override public String version() { return "0.0-test"; }
    @Override public int abiVersion() { return 1; }
    @Override public int detectIsa() { return 0; }

    @Override
    public void loadModel(String modelRef) {
        loadCalls.incrementAndGet();
        loaded = true;
    }

    @Override
    public boolean isLoaded() {
        return loaded;
    }

    @Override
    public String generate(String prompt, GenParams params) {
        generateCalls.incrementAndGet();
        if (generateSleepMs > 0) {
            try {
                Thread.sleep(generateSleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
        return "ok:" + prompt;
    }

    @Override
    public StreamSession generateStream(String prompt, GenParams params, TokenCallback callback) {
        streamCalls.incrementAndGet();
        callback.onToken("f");
        callback.onDone();
        return new StreamSession("f", false, null);
    }

    @Override
    public void cancel() {
        // no-op
    }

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
