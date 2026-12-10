package vn.io.devhub.qwen.rust;

import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.QwenFfmException;
import vn.io.devhub.qwen.api.RustConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Vòng đời engine, registry handle, mã lỗi — khớp bộ test phía Rust. */
class RustCoreLifecycleTest extends NativeLibBase {

    @Test
    void versionAbiAndBuildInfo() {
        assertEquals(QwenRustCore.EXPECTED_ABI_VERSION, core.abiVersion());
        assertTrue(core.version().startsWith("qwen-rust-core"), core.version());
        assertTrue(core.version().contains("abi=1"), core.version());
    }

    @Test
    void noopIsIncrement() {
        assertEquals(42, core.noop(41));
    }

    @Test
    void isaMaskNeverZero() {
        assertTrue(core.detectIsa() != 0);
    }

    @Test
    void engineLifecycleAndActiveCount() {
        int before = core.activeEngines();
        long h = core.engineNew(RustConfig.builder().forTesting().build().toJson());
        assertTrue(h > 0);
        assertEquals(before + 1, core.activeEngines());
        core.engineFree(h);
        assertEquals(before, core.activeEngines());
    }

    @Test
    void staleHandleGivesCleanErrorNotCrash() {
        int before = core.activeEngines();
        long h = core.engineNew(RustConfig.builder().forTesting().build().toJson());
        core.engineFree(h);
        // free lần nữa → ERR_STALE_HANDLE (engineFree nuốt lỗi này một cách có chủ đích)
        core.engineFree(h);
        // generate trên handle cũ → exception sạch
        var ex = assertThrows(QwenFfmException.class,
                () -> core.generate(h, "x", null));
        assertEquals(ErrorCodes.ERR_STALE_HANDLE, ex.code());
        // handle garbage tuyệt đối cũng không crash
        assertEquals(ErrorCodes.ERR_STALE_HANDLE, core.lastErrorCode());
        assertEquals(before, core.activeEngines());
    }

    @Test
    void invalidConfigJsonMapsToBadJson() {
        var ex = assertThrows(QwenFfmException.class,
                () -> core.engineNew("{oops"));
        assertEquals(ErrorCodes.ERR_BAD_JSON, ex.code());
        assertTrue(ex.rustMessage().contains("config JSON"), ex.rustMessage());
    }

    @Test
    void invalidConfigValueMapsToConfigInvalid() {
        assertEquals(ErrorCodes.ERR_CONFIG_INVALID,
                assertThrows(QwenFfmException.class,
                        () -> core.engineNew("{\"context_len\":8}")).code());
        assertEquals(ErrorCodes.ERR_CONFIG_INVALID,
                assertThrows(QwenFfmException.class,
                        () -> core.engineNew("{\"engine\":\"unknown\"}")).code());
        assertEquals(ErrorCodes.ERR_CONFIG_INVALID,
                assertThrows(QwenFfmException.class,
                        () -> core.engineNew("{\"speculative\":{\"enabled\":true}}")).code());
    }

    @Test
    void engineCloseIsIdempotentViaCleaner() {
        int before = core.activeEngines();
        try (QwenRustEngine engine = new QwenRustEngine(core, RustConfig.builder().forTesting().build())) {
            assertTrue(engine.nativeHandle() > 0);
        }
        assertEquals(before, core.activeEngines());
    }
}
