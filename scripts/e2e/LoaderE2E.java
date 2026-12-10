import vn.io.devhub.qwen.rust.QwenRustCore;

/** E2E loader: loadDefault() phải tự tải native từ "release" local + verify SHA-256 rồi nạp. */
public class LoaderE2E {
    public static void main(String[] args) {
        try (QwenRustCore core = QwenRustCore.loadDefault()) {
            System.out.println("E2E_OK version=" + core.version());
            System.out.println("E2E_OK abi=" + core.abiVersion());
            System.out.println("E2E_OK noop(41)=" + core.noop(41));
        }
    }
}
