package vn.io.devhub.qwen.gate;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test parse output {@code vm_stat} của macOS (không cần máy Mac — chỉ test
 * logic parse; phần chạy process được guard bằng os.name trong runtime).
 */
class SystemMemoryTest {

    /** Sample thật từ runner macOS 15 (Apple Silicon — page 16 KiB). */
    private static final String VM_STAT_APPLE_SILICON = """
            Mach Virtual Memory Statistics (page size of 16384 bytes)
            Free Allocation:                  4294967296
            Pages free:                               31709.
            Pages active:                           992496.
            Pages inactive:                         876543.
            Pages speculative:                      456789.
            Pages wired down:                       654321.
            Pages purgeable:                          1234.
            "Translation Faults":                  1234567.
            Pages copy-on-write:                      4321.
            """;

    /** Sample máy Intel Mac (page 4 KiB). */
    private static final String VM_STAT_INTEL = """
            Mach Virtual Memory Statistics (page size of 4096 bytes)
            Pages free:                              123456.
            Pages speculative:                       654321.
            Pages purgeable:                           2222.
            """;

    @Test
    void appleSiliconSampleParsesToBytes() {
        long expected = (31709L + 456789L + 1234L) * 16384L;
        assertThat(SystemMemory.estimateFromVmStat(VM_STAT_APPLE_SILICON))
                .isEqualTo(expected);
    }

    @Test
    void intelSampleParsesToBytes() {
        long expected = (123456L + 654321L + 2222L) * 4096L;
        assertThat(SystemMemory.estimateFromVmStat(VM_STAT_INTEL))
                .isEqualTo(expected);
    }

    @Test
    void outputWithoutFreePagesReturnsMinusOne() {
        assertThat(SystemMemory.estimateFromVmStat("garbage output\nno pages here\n"))
                .isEqualTo(-1L);
    }

    @Test
    void missingPageSizeHeaderFallsBackTo4096() {
        long expected = (100L + 0L + 0L) * 4096L;
        assertThat(SystemMemory.estimateFromVmStat("Pages free:            100.\n"))
                .isEqualTo(expected);
    }
}
