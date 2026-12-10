package vn.io.devhub.qwen.gate;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Test ngưỡng/options của gate: mốc reserve auto, presets, builder validate. */
class MemoryGateOptionsTest {

    @Test
    void autoReserveFollowsMeasuredAnchors() {
        // mốc 1.7B: file 1,28 GB → reserve 1,6 GB; cần tổng 2,88 GB (đo peak 2,92 GB)
        assertThat(MemoryGateOptions.autoReserveForSize(1_282_439_584L)).isEqualTo(1_600L << 20);
        // mốc 0.6B: file ~0,48 GB → reserve 1,2 GB; cần tổng ~1,68 GB (đo peak 1,67 GB)
        assertThat(MemoryGateOptions.autoReserveForSize(480L << 20)).isEqualTo(1_200L << 20);
        // stub/nhỏ → 512 MB
        assertThat(MemoryGateOptions.autoReserveForSize(10L << 20)).isEqualTo(512L << 20);
        assertThat(MemoryGateOptions.autoReserveForSize(0)).isEqualTo(512L << 20);
    }

    @Test
    void requiredFreeToLoadCombinesModelAndReserve() {
        MemoryGateOptions opts = MemoryGateOptions.builder()
                .modelSizeBytes(1L << 30).autoReserve(false).reserveBytes(600L << 20).build();
        assertThat(opts.requiredFreeToLoad(1L << 30)).isEqualTo((1L << 30) + (600L << 20));
        MemoryGateOptions auto = MemoryGateOptions.builder().autoReserve(true).build();
        assertThat(auto.requiredFreeToLoad(480L << 20)).isEqualTo((480L << 20) + (1_200L << 20));
    }

    @Test
    void presetsHaveFixedReserve() {
        assertThat(MemoryGateOptions.forQwen3_17B().effectiveReserveBytes(0)).isEqualTo(1_600L << 20);
        assertThat(MemoryGateOptions.forQwen3_06B().effectiveReserveBytes(0)).isEqualTo(1_200L << 20);
        assertThat(MemoryGateOptions.forQwen3_17B().autoReserve()).isFalse();
    }

    @Test
    void lenientAllowsEverything() {
        MemoryGateOptions opts = MemoryGateOptions.lenient();
        assertThat(opts.maxConcurrentRuns()).isEqualTo(Integer.MAX_VALUE);
        assertThat(opts.maxLoadedModels()).isEqualTo(Integer.MAX_VALUE);
        assertThat(opts.minFreeBytesToRun()).isZero();
        // reserve = 0 → chỉ còn điều kiện "avail >= modelBytes" ở beginLoad
        assertThat(opts.requiredFreeToLoad(1024)).isEqualTo(1024);
    }

    @Test
    void builderRejectsInvalidValues() {
        assertThatThrownBy(() -> MemoryGateOptions.builder().maxConcurrentRuns(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MemoryGateOptions.builder().maxLoadedModels(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MemoryGateOptions.builder().pollIntervalMs(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MemoryGateOptions.builder().waitTimeoutMs(-1).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defaultsAreSafeFor4GbEdge() {
        MemoryGateOptions d = MemoryGateOptions.defaults();
        assertThat(d.maxConcurrentRuns()).isEqualTo(1);
        assertThat(d.maxLoadedModels()).isEqualTo(1);
        assertThat(d.autoReserve()).isTrue();
        assertThat(d.minFreeBytesToRun()).isEqualTo(192L << 20);
    }
}
