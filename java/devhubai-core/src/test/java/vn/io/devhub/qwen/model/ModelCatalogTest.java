package vn.io.devhub.qwen.model;

import vn.io.devhub.qwen.api.QwenFfmException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Catalog: built-in model đủ metadata để tải + xác minh; register model riêng. */
class ModelCatalogTest {

    @Test
    void builtin_có_đủ_metadata() {
        assertThat(ModelCatalog.ids()).contains("qwen3-0.6b-q4km", "qwen3-1.7b-q4km");

        ModelSpec b17 = ModelCatalog.byId("qwen3-1.7b-q4km");
        assertThat(b17.fileName()).isEqualTo("Qwen3-1.7B-Q4_K_M.gguf");
        assertThat(b17.sizeBytes()).isEqualTo(1_282_439_584L);
        assertThat(b17.sha256Hex()).hasSize(64);
        assertThat(b17.url()).startsWith("https://huggingface.co/");

        ModelSpec b06 = ModelCatalog.byId("qwen3-0.6b-q4km");
        assertThat(b06.sizeBytes()).isEqualTo(484_219_808L);
        assertThat(b06.sha256Hex()).isNull(); // chưa công bố hash cho 0.6B — verify sẽ trả hash thực tế
    }

    @Test
    void id_lạ_báo_ERR_MODEL_NOT_FOUND_với_gợi_ý() {
        assertThatThrownBy(() -> ModelCatalog.byId("không-tồn-tại"))
                .isInstanceOf(QwenFfmException.class)
                .hasMessageContaining("qwen3-1.7b-q4km");
    }

    @Test
    void register_model_rieng_và_trùng_id_fail_fast() {
        ModelSpec custom = ModelSpec.builder("doi-model-rieng", "model.gguf", "https://nas.local/model.gguf")
                .sizeBytes(123)
                .build();
        try {
            ModelCatalog.register(custom);
            assertThat(ModelCatalog.byId("doi-model-rieng")).isSameAs(custom);
            assertThatThrownBy(() -> ModelCatalog.register(
                    ModelSpec.builder("doi-model-rieng", "other.gguf", "https://x.local/o.gguf").build()))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            ModelCatalog.unregister("doi-model-rieng"); // dọn để không ảnh hưởng test khác
        }
    }

    @Test
    void id_chứa_ký_tự_đường_dẫn_bị_từ_chối() {
        assertThatThrownBy(() -> ModelCatalog.register(
                ModelSpec.builder("../escape", "m.gguf", "https://x.local/m.gguf").build()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
