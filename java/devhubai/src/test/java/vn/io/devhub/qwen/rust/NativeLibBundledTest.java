package vn.io.devhub.qwen.rust;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test "tải về dùng được": đóng gói thư viện native thật (đã build
 * Rust) vào một jar đúng layout bundled, rồi để {@link NativeLibLoader} tự tìm —
 * bung ra cache và nạp qua FFM như khi người dùng chủ động đóng gói native
 * offline trong classpath.
 *
 * <p>Thiếu lib native (chưa build Rust) → SKIP, không fail.</p>
 */
class NativeLibBundledTest {

    static Path realLib;

    private static final String[] LIB_NAMES = {
            "libqwen_rs_core.so", "libqwen_rs_core.dylib", "qwen_rs_core.dll"};

    /**
     * Tìm native đã build trong {@code rust-core/target/release/} — CWD của
     * surefire là basedir module ({@code java/devhubai}) nên đi ngược lên tối
     * đa 4 cấp cha để tìm repo root.
     */
    static Path findBuiltLib() {
        Path dir = Path.of("").toAbsolutePath();
        for (int depth = 0; dir != null && depth < 4; depth++) {
            for (String name : LIB_NAMES) {
                Path p = dir.resolve("rust-core/target/release/" + name);
                if (Files.exists(p)) {
                    return p;
                }
            }
            dir = dir.getParent();
        }
        return null;
    }

    @BeforeAll
    static void requireRealLib() {
        realLib = findBuiltLib();
        assumeTrue(realLib != null,
                "Chưa build Rust core (rust-core/target/release/*) — SKIP test bundled native");
    }

    @Test
    void loaderResolvesBundledNativeFromJarAndLoadsIt() throws Exception {
        // KHÔNG dùng @TempDir: native được nạp qua libraryLookup với Arena.global()
        // (design "sống bằng tiến trình" — không unload) → trên Windows file DLL
        // bị khóa đến hết tiến trình, JUnit sẽ fail khi xóa temp. Quản lý thư mục
        // tạm riêng, xóa best-effort (Windows sẽ bỏ lại file đang map — vô hại).
        Path root = Files.createTempDirectory("devhubai-bundled-test");
        try {
            String entry = NativeLibLoader.bundledResourcePath();
            Path jar = root.resolve("devhubai-native-bundle-" + NativeLibLoader.platform() + ".jar");
            try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
                out.putNextEntry(new JarEntry(entry));
                Files.copy(realLib, out);
                out.closeEntry();
            }

            // Cache tách riêng cho test — không đụng cache người dùng
            Path cache = root.resolve("native-cache");
            System.setProperty("devhubai.native.dir", cache.toString());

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
            deleteRecursivelyBestEffort(root);
        }
    }

    /** Xóa đệ quy, bỏ qua file không xóa được (Windows: DLL đang map). */
    private static void deleteRecursivelyBestEffort(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // file bị khóa trên Windows — bỏ lại trong temp của runner
                }
            });
        } catch (Exception ignored) {
            // không đọc được cây thư mục — bỏ qua
        }
    }
}
