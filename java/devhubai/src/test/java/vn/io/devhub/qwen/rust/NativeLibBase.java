package vn.io.devhub.qwen.rust;

import org.junit.jupiter.api.BeforeAll;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Nền cho các integration test cần libqwen_rs_core.
 * Thiết lập: biến môi trường QRS_LIB_PATH trỏ tới .so/.dylib/.dll
 * (script {@code scripts/run_java_tests.sh} tự set). Nếu thiếu,
 * các test integration bị SKIP (assumeTrue) thay vì fail — để chạy
 * unit-only trên máy không build Rust.
 */
public abstract class NativeLibBase {

    static QwenRustCore core;

    @BeforeAll
    static void loadLibrary() {
        String env = System.getenv("QRS_LIB_PATH");
        boolean present = env != null && !env.isBlank() && Files.exists(Path.of(env.trim()));
        if (!present) {
            // Fallback: tìm native đã build trong rust-core/target/release/ — CWD
            // của surefire là basedir module nên đi ngược lên tối đa 4 cấp cha
            for (String name : new String[]{"libqwen_rs_core.so", "libqwen_rs_core.dylib", "qwen_rs_core.dll"}) {
                Path dir = Paths.get("").toAbsolutePath();
                for (int depth = 0; dir != null && depth < 4; depth++) {
                    Path p = dir.resolve("rust-core/target/release/" + name);
                    if (p.toFile().exists()) {
                        env = p.toString();
                        present = true;
                        break;
                    }
                    dir = dir.getParent();
                }
                if (present) {
                    break;
                }
            }
        }
        if (present) {
            core = QwenRustCore.load(Path.of(env.trim()));
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(present,
                "QRS_LIB_PATH chưa set hoặc file không tồn tại — SKIP integration test");
    }
}
