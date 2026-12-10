package vn.io.devhub.qwen.rust;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonUtilTest {

    private static final String STATS = """
            {"engine":"reference","model_loaded":true,"model_path":"stub://test","runs":3,
             "prompt_tokens":42,"output_tokens":96,"cancelled_runs":1,"last_ttft_us":1843,
             "last_total_us":152040,"last_tok_per_s":640.5,"avg_tok_per_s":622.75,
             "warmups":1,"n_threads":2,"context_len":4096,"prefill_batch":512,
             "scheduler":"paged","speculative_enabled":false,"isa":"AVX2","isa_mask":3,
             "handle":7,"abi_version":1,"registry_active":2}
            """;

    @Test
    void extractsStrings() {
        assertEquals("reference", JsonUtil.getString(STATS, "engine", "x"));
        assertEquals("stub://test", JsonUtil.getString(STATS, "model_path", "x"));
        assertEquals("x", JsonUtil.getString(STATS, "missing_key", "x"));
        assertNull(JsonUtil.getString(STATS, "missing_key", null));
    }

    @Test
    void extractsNumbers() {
        assertEquals(96, JsonUtil.getLong(STATS, "output_tokens", 0));
        assertEquals(1843, JsonUtil.getLong(STATS, "last_ttft_us", 0));
        assertEquals(640.5, JsonUtil.getDouble(STATS, "last_tok_per_s", 0), 1e-9);
        assertEquals(622.75, JsonUtil.getDouble(STATS, "avg_tok_per_s", 0), 1e-9);
        assertEquals(3, JsonUtil.getLong(STATS, "runs", 0));
    }

    @Test
    void extractsBooleans() {
        assertTrue(JsonUtil.getBool(STATS, "model_loaded", false));
        assertEquals(false, JsonUtil.getBool(STATS, "speculative_enabled", true));
    }

    @Test
    void escapesAreUnescaped() {
        String json = "{\"text\":\"dòng 1\\ndòng 2\\tvăn \\\"quoted\\\" \\\\ ok\"}";
        assertEquals("dòng 1\ndòng 2\tvăn \"quoted\" \\ ok", JsonUtil.getString(json, "text", ""));
    }

    @Test
    void keyInsideValueIsNotConfused() {
        String json = "{\"label\":\"fake: not a key\",\"real\":123}";
        assertEquals("fake: not a key", JsonUtil.getString(json, "label", ""));
        assertEquals(123, JsonUtil.getLong(json, "real", 0));
    }

    @Test
    void malformedReturnsFallback() {
        assertEquals(9, JsonUtil.getLong("not json at all", "runs", 9));
        assertEquals(0, JsonUtil.getLong("{\"runs\":}", "runs", 0));
    }
}
