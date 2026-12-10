package vn.io.devhub.qwen.rust;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test "tải về dùng được": đóng gói thư viện native thật (đã build
 * Rust) vào một natives jar đúng layout, rồi để {@link NativeLibLoader} tự tìm —
 * bung ra cache và nạp qua FFM như khi người dùng thêm dependency
 * {@code devhubai-natives-{platform}}.
 *
 * <p>Thiếu lib native (chưa build Rust) → SKIP, không fail.</p>
 */
class NativeLibBundledTest {

    @TempDir
    Path tmp;

    static Path realLib;

    @BeforeAll
    static void requireRealLib() {
        for (String name : new String[]{"libqwen_rs_core.so", "libqwen_rs_core.dylib", "qwen_rs_core.dll"}) {
            Path p = Path.of("rust-core/target/release/" + name);
            if (Files.exists(p)) {
                realLib = p;
                break;
            }
        }
        assumeTrue(realLib != null,
                "Chưa build Rust core (rust-core/target/release/*) — SKIP test bundled native");
    }

    @Test
    void loaderResolvesBundledNativeFromJarAndLoadsIt() throws Exception {
        String entry = NativeLibLoader.bundledResourcePath();
        Path jar = tmp.resolve("devhubai-natives-" + NativeLibLoader.platform() + "-0.1.0.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(entry));
            Files.copy(realLib, out);
            out.closeEntry();
        }

        // Cache tách riêng cho test — không đụng cache người dùng
        Path cache = tmp.resolve("native-cache");
        System.setProperty("devhubai.native.dir", cache.toString());
        try {
            Path resolved = NativeLibLoader.locateBundledInJar(jar);
            assertThat(resolved).isNotNull();
            assertThat(resolved.getFileName().toString()).isEqualTo(NativeLibLoader.libraryFileName());
            assertThat(Files.size(resolved)).isEqualTo(Files.size(realLib));
            // copy byte-for-byte (không nén sai, không cắt)
            assertThat(NativeLibLoader.sha256(resolved)).isEqualTo(NativeLibLoader.sha256(realLib));

            // Nạp FFM thật từ file đã bung — như engine sẽ làm sau khi người dùng tải SDK về
            try (QwenRustCore core = QwenRustCore.load(resolved)) {
                assertThat(core.abiVersion()).isEqualTo(QwenRustCore.EXPECTED_ABI_VERSION);
                assertThat(core.version()).contains("qwen-rust-core");
                // một lời gọi thật để chắc chắn binding chạy được
                assertThat(core.noop(41)).isEqualTo(42);
            }
        } finally {
            System.clearProperty("devhubai.native.dir");
        }
    }
}
