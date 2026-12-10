package vn.io.devhub.qwen.api;

import vn.io.devhub.qwen.rust.RustCoreProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Kiểm tra SPI discovery qua ServiceLoader — không cần thư viện native. */
class SpiDiscoveryTest {

    @Test
    void providerIsDiscoverableByName() {
        QwenEngineProvider p = QwenEngineProvider.find("qwen-rust-core");
        assertEquals("qwen-rust-core", p.name());
        assertInstanceOf(RustCoreProvider.class, p);
    }

    @Test
    void unknownProviderFailsWithClearMessage() {
        var ex = assertThrows(IllegalStateException.class,
                () -> QwenEngineProvider.find("không-tồn-tại"));
        assertTrue(ex.getMessage().contains("không-tồn-tại"));
    }
}
