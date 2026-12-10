package vn.io.devhub.qwen.rust;

import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Định vị và nạp thư viện native {@code libqwen_rs_core} (cdylib Rust) cho
 * platform hiện tại, theo thứ tự ưu tiên — thiết kế "tải về dùng được":
 *
 * <ol>
 *   <li><b>Đường dẫn tường minh</b> — {@code -Dqwen.rust.library-path} hoặc biến
 *       môi trường {@code QRS_LIB_PATH} (dev/CI tự build Rust);</li>
 *   <li><b>Bundled trong classpath</b> — resource
 *       {@code native/qwen-rs-core/{platform}/{tên-lib}} (jar SDK mặc định KHÔNG
 *       chứa native — chỉ dùng khi ai đó chủ ý đóng gói thêm để chạy offline);</li>
 *   <li><b>Cache của lần tải trước</b> —
 *       {@code ~/.cache/devhubai/native/{version}/{tên-lib}};</li>
 *   <li><b>Tự tải từ GitHub Release</b> — MẶC ĐỊNH: loader detect OS/arch rồi
 *       tải {@code devhubai-native-{platform}} từ release
 *       {@code v{version}} của repo {@code Devhub-Solutions/DevhubAI},
 *       <b>kiểm tra SHA-256</b> (checksum nhúng trong jar tại
 *       {@link #CHECKSUMS_RESOURCE}, fallback file {@code SHA256SUMS.txt} trên
 *       cùng release) trước khi ghi cache và nạp — tắt bằng
 *       {@code -Ddevhubai.natives.download=false};</li>
 *   <li><b>System.loadLibrary</b> — fallback cuối (lib nằm trong
 *       java.library.path).</li>
 * </ol>
 *
 * <p>Tại sao native nằm trên GitHub Release thay vì Maven Central: jar SDK trên
 * Central giữ nhỏ gọn (~2 MB bundle thay vì ~450 MB nếu nhúng 5 native) —
 * Maven Central chỉ cần API Java; native nặng được host miễn phí trên GitHub
 * Releases kèm checksum. Không dùng dependency ngoài: tải qua
 * {@link java.net.http.HttpClient}. Cache theo phiên bản SDK nên nâng cấp
 * không đè native cũ (quan trọng trên Windows — không xóa được DLL đang load).</p>
 *
 * <p>Platform được chuẩn hóa thành ID trùng với tên asset trên release:
 * {@code linux-x86_64, linux-aarch64, macos-x86_64, macos-aarch64, windows-x86_64}.</p>
 */
public final class NativeLibLoader {

    /** Prefix tên asset native đính kèm GitHub Release. */
    public static final String ASSET_PREFIX = "devhubai-native-";
    /** Tên file danh sách checksum trên release (định dạng {@code sha256sum}). */
    public static final String SUMS_FILE = "SHA256SUMS.txt";
    /** Resource nhúng checksum trong jar SDK — CI sinh lúc release. */
    public static final String CHECKSUMS_RESOURCE = "META-INF/devhubai/native-checksums.properties";
    /** Đường dẫn resource khi native được đóng gói bundled (chế độ offline chủ động). */
    public static final String RESOURCE_ROOT = "native/qwen-rs-core/";
    /** Repo GitHub host release native. */
    public static final String RELEASE_REPO = "Devhub-Solutions/DevhubAI";
    /** Template mặc định URL release: {@code {version}} được thay bằng phiên bản SDK. */
    public static final String DEFAULT_RELEASE_URL =
            "https://github.com/" + RELEASE_REPO + "/releases/download/v{version}";

    private NativeLibLoader() {}

    // ------------------------------------------------------------------
    // Platform detection
    // ------------------------------------------------------------------

    /** ID platform chuẩn hóa, trùng hậu tố asset {@code devhubai-native-*}. */
    public static String platform() {
        String os = System.getProperty("os.name", "").toLowerCase();
        String osId;
        if (os.contains("win")) {
            osId = "windows";
        } else if (os.contains("mac") || os.contains("darwin")) {
            osId = "macos";
        } else if (os.contains("linux") || os.contains("aix") || os.contains("sunos")) {
            osId = "linux";
        } else {
            throw new UnsupportedOperationException("Hệ điều hành không hỗ trợ: " + os
                    + " — đặt QRS_LIB_PATH để dùng thư viện tự build");
        }
        return osId + "-" + arch();
    }

    /** {@code x86_64} hoặc {@code aarch64} — khớp target Rust và tên asset. */
    public static String arch() {
        String a = System.getProperty("os.arch", "").toLowerCase();
        if (a.equals("amd64") || a.equals("x86_64") || a.equals("x64")) {
            return "x86_64";
        }
        if (a.equals("aarch64") || a.equals("arm64")) {
            return "aarch64";
        }
        throw new UnsupportedOperationException("Kiến trúc CPU không hỗ trợ: " + a);
    }

    /** Tên file thư viện native theo quy ước của từng OS (cdylib Rust). */
    public static String libraryFileName() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            return "qwen_rs_core.dll";
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return "libqwen_rs_core.dylib";
        }
        return "libqwen_rs_core.so";
    }

    /** Đường dẫn resource đầy đủ của native cho platform hiện tại. */
    static String bundledResourcePath() {
        return RESOURCE_ROOT + platform() + "/" + libraryFileName();
    }

    // ------------------------------------------------------------------
    // Phiên bản SDK (để cache + tải đúng release)
    // ------------------------------------------------------------------

    /**
     * Phiên bản SDK: property {@code devhubai.sdk.version} → file được Maven
     * filter {@code /devhubai/version.properties} → "0.0.0-local" khi chạy
     * từ source chưa đóng gói.
     */
    public static String sdkVersion() {
        String p = System.getProperty("devhubai.sdk.version");
        if (p != null && !p.isBlank()) {
            return p.trim();
        }
        try (InputStream in = NativeLibLoader.class.getResourceAsStream("/devhubai/version.properties")) {
            if (in != null) {
                Properties props = new Properties();
                props.load(in);
                String v = props.getProperty("version");
                if (v != null && !v.isBlank()) {
                    return v.trim();
                }
            }
        } catch (Exception ignored) {
            // rơi xuống fallback bên dưới
        }
        Package pkg = NativeLibLoader.class.getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null) {
            return pkg.getImplementationVersion();
        }
        return "0.0.0-local";
    }

    // ------------------------------------------------------------------
    // GitHub Release: URL + tên asset + checksum
    // ------------------------------------------------------------------

    /**
     * Base URL release chứa native: property/env
     * {@code devhubai.natives.release-url} / {@code DEVHUBAI_NATIVES_RELEASE_URL}
     * (template chứa {@code {version}}) — mặc định GitHub Releases của repo
     * {@value #RELEASE_REPO}.
     */
    public static String releaseBaseUrl() {
        String p = System.getProperty("devhubai.natives.release-url");
        if (p == null || p.isBlank()) {
            p = System.getenv("DEVHUBAI_NATIVES_RELEASE_URL");
        }
        String base = (p == null || p.isBlank()) ? DEFAULT_RELEASE_URL : p.trim();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base.replace("{version}", sdkVersion());
    }

    /** Tên asset native trên GitHub Release cho platform: {@code devhubai-native-<platform>.<ext>}. */
    public static String releaseAssetName(String platform) {
        String ext;
        if (platform.startsWith("windows")) {
            ext = "dll";
        } else if (platform.startsWith("macos")) {
            ext = "dylib";
        } else {
            ext = "so";
        }
        return ASSET_PREFIX + platform + "." + ext;
    }

    /** URL đầy đủ của asset native cho platform hiện tại. */
    public static String releaseAssetUrl(String platform) {
        return releaseBaseUrl() + "/" + releaseAssetName(platform);
    }

    // ------------------------------------------------------------------
    // Resolve tổng
    // ------------------------------------------------------------------

    /**
     * Trả về đường dẫn thư viện native sẵn sàng nạp, hoặc {@code null} nếu
     * không tìm thấy theo cả bundled lẫn download (caller xử lý fallback cuối).
     *
     * @throws vn.io.devhub.qwen.rust.NativeLibLoader.ChecksumException khi tải
     *         được file nhưng checksum KHÔNG khớp / không xác thực được (lỗi
     *         bảo mật — caller không được fallback sang cách nạp khác)
     */
    public static Path resolve(boolean allowDownload) throws ChecksumException {
        Path bundled = locateBundled(null);
        if (bundled != null) {
            return bundled;
        }
        if (!allowDownload || !Boolean.parseBoolean(
                System.getProperty("devhubai.natives.download", "true"))) {
            return null;
        }
        return locateDownloaded();
    }

    /** Thông điệp lỗi gộp khi mọi cách đều thất bại — nói rõ người dùng phải làm gì. */
    public static String explainFailure(String osMessage) {
        String asset = releaseAssetName(platform());
        return """
                Không tìm thấy thư viện native qwen_rs_core cho %s.

                Các cách đã thử: QRS_LIB_PATH / -Dqwen.rust.library-path → %s
                  bundled classpath: %s
                  cache + tải tự động từ GitHub Release: %s
                  System.loadLibrary: %s

                Với dependency chuẩn vn.io.devhub:devhubai, native được tải TỰ ĐỘNG
                lần đầu chạy (SHA-256 được kiểm tra trước khi nạp). Cách xử lý (chọn một):
                  1) Kiểm tra mạng/proxy rồi chạy lại — native (~90 MB) được tải về
                     cache một lần duy nhất: ~/.cache/devhubai/native/%s
                  2) Máy không có mạng: tải %s từ
                     %s
                     (kèm %s) rồi chép vào thư mục cache trên với tên %s
                  3) Tự build Rust core và chỉ đường dẫn:
                       export QRS_LIB_PATH=rust-core/target/release/%s"""
                .formatted(platform(), System.getProperty("qwen.rust.library-path", "$QRS_LIB_PATH (chưa đặt)"),
                        bundledResourcePath(), releaseAssetUrl(platform()),
                        osMessage == null ? "thất bại" : osMessage,
                        sdkVersion(), asset, releaseBaseUrl(), SUMS_FILE, libraryFileName(),
                        libraryFileName());
    }

    // ------------------------------------------------------------------
    // Bundled trong classpath
    // ------------------------------------------------------------------

    /**
     * Tìm resource native trong classpath, bung ra cache và trả đường dẫn.
     * {@code cl == null} dùng classloader context/hiện tại.
     */
    public static Path locateBundled(ClassLoader cl) {
        String path = bundledResourcePath();
        ClassLoader loader = cl != null ? cl
                : (Thread.currentThread().getContextClassLoader() != null
                        ? Thread.currentThread().getContextClassLoader()
                        : NativeLibLoader.class.getClassLoader());
        try {
            Enumeration<URL> urls = loader.getResources(path);
            if (!urls.hasMoreElements()) {
                return null;
            }
            URL url = urls.nextElement();
            Path target = cacheDir().resolve(libraryFileName());
            if (Files.exists(target) && Files.size(target) > 0) {
                return target; // cache cùng phiên bản — dùng lại
            }
            copyStreamAtomic(url.openStream(), target);
            setExecutable(target);
            return target;
        } catch (UnsupportedOperationException e) {
            throw e;
        } catch (Exception e) {
            return null; // bundled có vấn đề → nhường download/fallback
        }
    }

    /** Bung entry từ một file jar cụ thể — dùng trong test. */
    static Path extractJarEntry(Path jarFile, String entryName, Path targetFile) throws Exception {
        try (JarFile jar = new JarFile(jarFile.toFile())) {
            JarEntry entry = jar.getJarEntry(entryName);
            if (entry == null) {
                return null;
            }
            copyStreamAtomic(jar.getInputStream(entry), targetFile);
            setExecutable(targetFile);
            return targetFile;
        }
    }

    /** Hạ xuống lớp package-private cho test: URLClassLoader trỏ trực tiếp vào jar chứa native. */
    static Path locateBundledInJar(Path jarFile) throws Exception {
        try (URLClassLoader cl = new URLClassLoader(new URL[]{jarFile.toUri().toURL()},
                NativeLibLoader.class.getClassLoader())) {
            return locateBundled(cl);
        }
    }

    // ------------------------------------------------------------------
    // Tự tải native từ GitHub Release + kiểm tra SHA-256
    // ------------------------------------------------------------------

    /** Được ném khi native tải về không xác thực được checksum — fail closed, KHÔNG fallback. */
    static final class ChecksumException extends java.io.IOException {
        ChecksumException(String message) {
            super(message);
        }

        ChecksumException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Trả về native trong cache nếu đã tải trước đó; chưa có thì tải asset đúng
     * platform từ GitHub Release, kiểm SHA-256 rồi ghi cache.
     *
     * @return đường dẫn native sẵn sàng nạp, hoặc {@code null} khi tải thất bại
     *         (mạng/404) — caller fallback System.loadLibrary + explainFailure
     * @throws ChecksumException khi checksum không khớp hoặc không tìm được
     *         checksum chuẩn (lỗi bảo mật — file đã xóa, caller KHÔNG được nạp)
     */
    public static Path locateDownloaded() throws ChecksumException {
        Path cache = cacheDir();
        Path target = cache.resolve(libraryFileName());
        if (isNonEmptyFile(target)) {
            return target; // cache từ lần tải trước — dùng lại
        }
        String url = releaseAssetUrl(platform());
        Path part = cache.resolve(libraryFileName() + ".part-" + Thread.currentThread().threadId());
        try {
            HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(java.time.Duration.ofMinutes(10))
                    .header("User-Agent", "devhubai-sdk/" + sdkVersion())
                    .GET().build();
            HttpResponse<Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(part,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING));
            if (resp.statusCode() != 200) {
                deleteQuietly(part);
                return null; // release chưa có native cho platform này
            }
            verifySha256OrThrow(resp.body(), platform());
            Files.move(resp.body(), target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            setExecutable(target);
            return target;
        } catch (ChecksumException e) {
            deleteQuietly(part);
            throw e; // checksum lệch / chưa xác thực — caller không được dùng file này
        } catch (Exception e) {
            deleteQuietly(part);
            return null; // mạng/proxy vấn đề — nhường fallback + explainFailure
        }
    }

    /** File tồn tại và có dung lượng > 0 — cache hỏng (I/O) coi như chưa có, tải lại. */
    private static boolean isNonEmptyFile(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Dọn file tạm lỗi — best-effort, không quăng exception. */
    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (Exception ignored) {
            // để lại file rác nhỏ — lần chạy sau sẽ đè lên (TRUNCATE_EXISTING)
        }
    }

    /**
     * Kiểm SHA-256 của file tải về so với checksum chuẩn: resource nhúng
     * {@link #CHECKSUMS_RESOURCE} trước, rồi file {@link #SUMS_FILE} trên cùng
     * release. {@code -Ddevhubai.natives.verify=false} tắt kiểm tra (không khuyến
     * nghị). Không tìm được checksum chuẩn nào → fail closed (từ chối nạp).
     */
    static void verifySha256OrThrow(Path file, String platform) throws ChecksumException {
        if (!Boolean.parseBoolean(System.getProperty("devhubai.natives.verify", "true"))) {
            System.err.println("[devhubai] CẢNH BÁO: devhubai.natives.verify=false — native "
                    + file + " được nạp KHÔNG kiểm tra SHA-256");
            return;
        }
        String expected = embeddedChecksum(platform);
        if (expected == null) {
            expected = checksumFromSumsFile(platform);
        }
        if (expected == null || expected.isBlank()) {
            throw new ChecksumException("""
                    Không tìm được checksum chuẩn cho %s (đã thử resource %s và %s) \
                    — từ chối nạp native chưa xác thực. Đặt -Ddevhubai.natives.verify=false \
                    nếu hiểu rủi ro, hoặc dùng QRS_LIB_PATH với lib tự build."""
                    .formatted(platform, CHECKSUMS_RESOURCE, releaseBaseUrl() + "/" + SUMS_FILE));
        }
        String actual;
        try {
            actual = sha256(file);
        } catch (java.io.IOException e) {
            throw new ChecksumException("Không đọc được file đã tải để kiểm SHA-256: " + file, e);
        }
        if (!actual.equalsIgnoreCase(expected)) {
            throw new ChecksumException("""
                    SHA-256 của native tải về KHÔNG khớp: %s (đã xóa).
                      expected: %s
                      actual:   %s
                    Nguồn chuẩn: %s — network trung gian sửa file hoặc release sai. \
                    Không nạp file này.""".formatted(file, expected, actual,
                    releaseBaseUrl() + "/" + SUMS_FILE));
        }
    }

    /** Checksum nhúng trong jar cho platform — {@code null} nếu không có. */
    static String embeddedChecksum(String platform) {
        try (InputStream in = NativeLibLoader.class.getResourceAsStream("/" + CHECKSUMS_RESOURCE)) {
            if (in == null) {
                return null;
            }
            Properties props = new Properties();
            props.load(in);
            String v = props.getProperty(platform);
            return v == null || v.isBlank() ? null : v.trim();
        } catch (Exception e) {
            return null;
        }
    }

    /** Tải {@code SHA256SUMS.txt} trên release và trả checksum của asset platform — {@code null} nếu 404/lỗi. */
    static String checksumFromSumsFile(String platform) {
        String asset = releaseAssetName(platform);
        try {
            HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(releaseBaseUrl() + "/" + SUMS_FILE))
                    .timeout(java.time.Duration.ofMinutes(2))
                    .header("User-Agent", "devhubai-sdk/" + sdkVersion())
                    .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return null;
            }
            return checksumFromSumsContent(resp.body(), asset);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Parse nội dung file {@code SHA256SUMS.txt} (định dạng {@code sha256sum}:
     * {@code <hex>  <tên-file>}, chế độ binary có prefix {@code *}) — trả
     * checksum của asset, {@code null} nếu không có.
     */
    static String checksumFromSumsContent(String content, String assetName) {
        if (content == null || assetName == null) {
            return null;
        }
        for (String line : content.split("\r?\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split("\\s+", 2);
            if (parts.length != 2 || !parts[0].matches("[0-9a-fA-F]{64}")) {
                continue;
            }
            String fileName = parts[1].trim();
            if (fileName.startsWith("*")) { // marker binary mode của sha256sum
                fileName = fileName.substring(1);
            }
            if (fileName.equals(assetName)) {
                return parts[0].toLowerCase();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Cache helpers
    // ------------------------------------------------------------------

    /** Thư mục cache native: {@code -Ddevhubai.native.dir} → env → ~/.cache/devhubai/native/{version}. */
    public static Path cacheDir() {
        String p = System.getProperty("devhubai.native.dir");
        if (p == null || p.isBlank()) {
            p = System.getenv("DEVHUBAI_NATIVE_DIR");
        }
        Path root;
        if (p != null && !p.isBlank()) {
            root = Path.of(p.trim());
        } else {
            String home = System.getProperty("user.home", ".");
            root = Path.of(home, ".cache", "devhubai", "native", sdkVersion());
        }
        try {
            Files.createDirectories(root);
        } catch (Exception e) {
            throw new IllegalStateException("Không tạo được thư mục cache native: " + root, e);
        }
        return root;
    }

    private static void copyStreamAtomic(InputStream in, Path target) throws Exception {
        Path tmp = target.resolveSibling(target.getFileName() + ".part-" + Thread.currentThread().threadId());
        try (in) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void setExecutable(Path file) {
        try {
            Files.setPosixFilePermissions(file,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (Exception ignored) {
            // Windows / không hỗ trợ POSIX — bỏ qua
        }
    }

    /** SHA-256 hex của file. */
    static String sha256(Path file) throws java.io.IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM thiếu SHA-256", e); // không bao giờ xảy ra
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** Danh sách cách phân giải để log/debug. */
    static List<String> describeResolutionOrder() {
        List<String> steps = new ArrayList<>();
        steps.add("property/env: qwen.rust.library-path / QRS_LIB_PATH");
        steps.add("bundled classpath: " + bundledResourcePath());
        steps.add("cache lần tải trước: " + cacheDir().resolve(libraryFileName()));
        steps.add("download + SHA-256: " + releaseAssetUrl(platform()));
        steps.add("System.loadLibrary(\"qwen_rs_core\")");
        return steps;
    }
}
