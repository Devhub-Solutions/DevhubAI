package vn.io.devhub.qwen.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EngineStatsTest {

    @Test
    void parsesFlatStatsJson() {
        String json = """
                {"engine":"reference","model_loaded":true,"model_path":"stub://x","runs":5,
                 "prompt_tokens":11,"output_tokens":120,"cancelled_runs":2,"last_ttft_us":2100,
                 "last_total_us":350000,"last_tok_per_s":400.25,"avg_tok_per_s":395.5,
                 "warmups":1,"isa":"AVX-512+VNNI","handle":9,"abi_version":1,"registry_active":4}
                """;
        EngineStats s = EngineStats.parse(json);
        assertEquals("reference", s.engine());
        assertTrue(s.modelLoaded());
        assertEquals("stub://x", s.modelPath());
        assertEquals(5, s.runs());
        assertEquals(120, s.outputTokens());
        assertEquals(2100, s.lastTtftUs());
        assertEquals(400.25, s.lastTokPerSec(), 1e-9);
        assertEquals(395.5, s.avgTokPerSec(), 1e-9);
        assertEquals(2, s.cancelledRuns());
        assertEquals("AVX-512+VNNI", s.isa());
        assertEquals(9, s.handle());
        assertEquals(4, s.registryActive());
        assertEquals(2.1, s.lastTtftMs(), 1e-9);
        assertTrue(s.summary().contains("engine=reference"));
    }

    @Test
    void missingFieldsFallBack() {
        EngineStats s = EngineStats.parse("{}");
        assertEquals("unknown", s.engine());
        assertFalse(s.modelLoaded());
        assertEquals(0, s.runs());
        assertEquals("", s.isa());
    }
}
