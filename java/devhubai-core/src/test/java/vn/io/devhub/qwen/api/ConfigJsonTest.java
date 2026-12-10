package vn.io.devhub.qwen.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConfigJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void rustConfigJsonIsComplete() throws Exception {
        String json = RustConfig.builder().forTesting().build().toJson();
        var tree = mapper.readTree(json);
        assertEquals("reference", tree.get("engine").asText());
        assertEquals(0, tree.get("sim").get("ttft_ms").asLong());
        assertEquals(4096, tree.get("context_len").asLong());
        assertEquals(false, tree.get("speculative").get("enabled").asBoolean());
        assertEquals("", tree.get("isq").get("kind").asText());
    }

    @Test
    void rustConfigSpeculativeJson() throws Exception {
        String json = RustConfig.builder()
                .speculative(true, "/models/draft.gguf")
                .speculativeTopK(6)
                .speculativeMaxSeq(12)
                .build().toJson();
        var tree = mapper.readTree(json);
        assertEquals(true, tree.get("speculative").get("enabled").asBoolean());
        assertEquals("/models/draft.gguf", tree.get("speculative").get("draft_path").asText());
        assertEquals(6, tree.get("speculative").get("top_k").asLong());
        assertEquals(12, tree.get("speculative").get("max_seq").asLong());
    }

    @Test
    void genParamsJsonShape() throws Exception {
        String json = GenParams.builder()
                .maxTokens(64).temperature(0.3).topP(0.8).topK(20)
                .seed(42).addStop("</s>").addStop("<|end|>")
                .build().toJson();
        var tree = mapper.readTree(json);
        assertEquals(64, tree.get("max_tokens").asLong());
        assertEquals(0.3, tree.get("temperature").asDouble(), 1e-9);
        assertEquals(42, tree.get("seed").asLong());
        assertEquals(List.of("</s>", "<|end|>"), mapper.readValue(
                tree.get("stop").toString(), List.class));
    }

    @Test
    void builderValidationThrowsEarly() {
        assertThrows(IllegalArgumentException.class, () -> GenParams.builder().maxTokens(0));
        assertThrows(IllegalArgumentException.class, () -> GenParams.builder().topP(1.4));
        assertThrows(IllegalArgumentException.class, () -> GenParams.builder().topK(0));
        assertThrows(IllegalArgumentException.class, () -> GenParams.builder().temperature(3.0));
    }

    @Test
    void jsonEscapesSpecialCharacters() throws Exception {
        RustConfig cfg = RustConfig.builder().tokenizerDir("dir with \"quotes\"\nnewline\ttab").build();
        var tree = mapper.readTree(cfg.toJson());
        assertEquals("dir with \"quotes\"\nnewline\ttab", tree.get("tokenizer_dir").asText());
    }
}
