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
 *       {@code native/qwen-rs-core/{platform}/{tên-lib}} (có trong artifact
 *       {@code devhubai-natives-{platform}} — chế độ offline, thêm 1 dep
 *       scope runtime là chạy không cần mạng);</li>
 *   <li><b>Tự tải từ Maven Central</b> — MẶC ĐỊNH cho người dùng chỉ thêm
 *       dependency {@code vn.io.devhub:devhubai}: loader tự tải
 *       {@code vn.io.devhub:devhubai-natives-{platform}} đúng phiên bản SDK về
 *       cache cục bộ, bung ra rồi nạp (tắt bằng
 *       {@code -Ddevhubai.natives.download=false});</li>
 *   <li><b>System.loadLibrary</b> — fallback cũ (lib nằm trong java.library.path).</li>
 * </ol>
 *
 * <p>Không dùng dependency ngoài: tải qua {@link java.net.http.HttpClient},
 * bung jar qua {@link java.util.jar.JarFile}. Cache theo phiên bản SDK nên nâng
 * cấp không đè native cũ (quan trọng trên Windows — không xóa được DLL đang load).</p>
 *
 * <p>Platform được chuẩn hóa thành ID trùng với tên artifact natives:
 * {@code linux-x86_64, linux-aarch64, macos-x86_64, macos-aarch64, windows-x86_64}.</p>
 */
public final class NativeLibLoader {

    /** Tên artifact con chứa native cho platform hiện tại. */
    public static final String NATIVES_GROUP = "vn.io.devhub";
    public static final String NATIVES_PREFIX = "devhubai-natives-";
    /** Đường dẫn resource bên trong natives jar. */
    public static final String RESOURCE_ROOT = "native/qwen-rs-core/";

    private NativeLibLoader() {}

    // ------------------------------------------------------------------
    // Platform detection
    // ------------------------------------------------------------------

    /** ID platform chuẩn hóa, trùng hậu tố artifact {@code devhubai-natives-*}. */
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

    /** {@code x86_64} hoặc {@code aarch64} — khớp target Rust và tên artifact. */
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
    // Phiên bản SDK (để cache + tải đúng artifact natives)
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
    // Resolve tổng
    // ------------------------------------------------------------------

    /**
     * Trả về đường dẫn thư viện native sẵn sàng nạp, hoặc {@code null} nếu
     * không tìm thấy theo cả bundled lẫn download (caller xử lý fallback cuối).
     */
    public static Path resolve(boolean allowDownload) {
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
        String url = nativesJarUrl();
        return """
                Không tìm thấy thư viện native qwen_rs_core cho %s.

                Các cách đã thử: QRS_LIB_PATH / -Dqwen.rust.library-path → %s
                  bundled classpath: %s
                  tải tự động: %s
                  System.loadLibrary: %s

                Với dependency chuẩn vn.io.devhub:devhubai, native được tải TỰ ĐỘNG
                lần đầu chạy. Cách xử lý (chọn một):
                  1) Kiểm tra mạng/proxy rồi chạy lại — native (~90 MB) được tải về
                     cache một lần duy nhất: ~/.cache/devhubai/native/%s
                  2) Máy không có mạng (offline): thêm natives jar vào classpath:
                       <dependency>
                         <groupId>vn.io.devhub</groupId>
                         <artifactId>devhubai-natives-%s</artifactId>
                         <version>%s</version>
                         <scope>runtime</scope>
                       </dependency>
                     (hoặc tải jar thủ công rồi đặt -Ddevhubai.natives.repo=<mirror>)
                  3) Tự build Rust core và chỉ đường dẫn:
                       export QRS_LIB_PATH=rust-core/target/release/%s"""
                .formatted(platform(), System.getProperty("qwen.rust.library-path", "$QRS_LIB_PATH (chưa đặt)"),
                        bundledResourcePath(), url, osMessage == null ? "thất bại" : osMessage,
                        sdkVersion(), platform(), sdkVersion(), libraryFileName());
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

    /** Bung entry từ một file jar cụ thể — dùng trong test và bởi locateDownloaded. */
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

    /** Hạ xuống lớp package-private cho test: URLClassLoader trỏ trực tiếp vào natives jar. */
    static Path locateBundledInJar(Path jarFile) throws Exception {
        try (URLClassLoader cl = new URLClassLoader(new URL[]{jarFile.toUri().toURL()},
                NativeLibLoader.class.getClassLoader())) {
            return locateBundled(cl);
        }
    }

    // ------------------------------------------------------------------
    // Tự tải natives jar từ Maven repository
    // ------------------------------------------------------------------

    /** URL trực tiếp của natives jar cho platform hiện tại (repo1 hoặc mirror). */
    public static String nativesJarUrl() {
        String repo = repositoryBase();
        String v = sdkVersion();
        String artifact = NATIVES_PREFIX + platform();
        return "%s/%s/%s/%s/%s-%s.jar".formatted(
                repo, NATIVES_GROUP.replace('.', '/'), artifact, v, artifact, v);
    }

    /** Repo Maven cho auto-download: property/env mirror hoặc Maven Central. */
    public static String repositoryBase() {
        String p = System.getProperty("devhubai.natives.repo");
        if (p == null || p.isBlank()) {
            p = System.getenv("DEVHUBAI_NATIVES_REPO");
        }
        String base = (p == null || p.isBlank()) ? "https://repo1.maven.org/maven2" : p.trim();
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    /** Tải natives jar về cache rồi bung native ra — trả path hoặc null khi 404. */
    public static Path locateDownloaded() {
        Path cache = cacheDir();
        String url = nativesJarUrl();
        Path jarTarget = cache.resolve(NATIVES_PREFIX + platform() + "-" + sdkVersion() + ".jar");
        try {
            if (!Files.exists(jarTarget) || Files.size(jarTarget) == 0) {
                HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(java.time.Duration.ofMinutes(10))
                        .header("User-Agent", "devhubai-sdk/" + sdkVersion())
                        .GET().build();
                HttpResponse<Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(
                        cache.resolve(jarTarget.getFileName() + ".part"),
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING));
                if (resp.statusCode() == 404) {
                    Files.deleteIfExists(resp.body());
                    return null; // phiên bản chưa publish natives cho platform này
                }
                if (resp.statusCode() != 200) {
                    Files.deleteIfExists(resp.body());
                    return null;
                }
                Files.move(resp.body(), jarTarget, StandardCopyOption.REPLACE_EXISTING);
            }
            Path lib = extractJarEntry(jarTarget, bundledResourcePath(),
                    cache.resolve(libraryFileName()));
            return lib != null && Files.size(lib) > 0 ? lib : null;
        } catch (Exception e) {
            return null;
        }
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

    /** SHA-256 hex của file — dùng khi ghi log kiểm tra (không bắt buộc nạp). */
    static String sha256(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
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
        steps.add("download: " + nativesJarUrl());
        steps.add("System.loadLibrary(\"qwen_rs_core\")");
        return steps;
    }
}
