package vn.io.devhub.qwen.rust;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration test luồng "tải về dùng được" KHÔNG cần mạng thật: dựng một HTTP
 * server local giả lập GitHub Release (asset native + {@code SHA256SUMS.txt}),
 * trỏ {@code devhubai.natives.release-url} vào đó và để
 * {@link NativeLibLoader#locateDownloaded()} chạy trọn vòng: tải → kiểm
 * SHA-256 → ghi cache → dùng lại cache. checksum sai / thiếu checksum → fail
 * closed (ném IOException, xóa file, không nạp).
 */
class NativeReleaseDownloadTest {

    @TempDir
    Path tmp;

    static HttpServer server;
    static final AtomicInteger assetDownloads = new AtomicInteger();
    /** Nội dung SHA256SUMS.txt hiện tại trên server giả — {@code null} = không có file (404). */
    static volatile String sumsContent;
    static byte[] payload;
    static String expectedSha;
    static String platform;
    static String assetName;

    @BeforeAll
    static void startFakeReleaseServer() throws Exception {
        platform = NativeLibLoader.platform();
        assetName = NativeLibLoader.releaseAssetName(platform);
        payload = ("FAKE-NATIVE-BYTES-" + platform + "-\u00e0\u1ee5-\u26a1")
                .getBytes(StandardCharsets.UTF_8);
        expectedSha = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(payload));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                String path = exchange.getRequestURI().getPath();
                String name = path.substring(path.lastIndexOf('/') + 1);
                if (name.equals(assetName)) {
                    assetDownloads.incrementAndGet();
                    exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
                    exchange.sendResponseHeaders(200, payload.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(payload);
                    }
                } else if (name.equals(NativeLibLoader.SUMS_FILE)) {
                    String sums = sumsContent;
                    if (sums == null) {
                        exchange.sendResponseHeaders(404, -1);
                        exchange.close();
                    } else {
                        byte[] body = sums.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(body);
                        }
                    }
                } else {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                }
            } catch (IOException ignored) {
                // client hủy kết nối giữa chừng — bỏ qua
            }
        });
        server.start();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        sumsContent = null;
    }

    private void setProps(Path cacheDir, String sums) {
        sumsContent = sums;
        System.setProperty("devhubai.natives.release-url",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/fake-release/v{version}");
        System.setProperty("devhubai.native.dir", cacheDir.toString());
    }

    private void clearProps() {
        System.clearProperty("devhubai.natives.release-url");
        System.clearProperty("devhubai.native.dir");
        sumsContent = null;
    }

    @Test
    void downloadsFromReleaseVerifiesShaAndCaches() throws Exception {
        Path cache = tmp.resolve("cache-good");
        setProps(cache, expectedSha + "  " + assetName + "\n");
        try {
            Path target = cache.resolve(NativeLibLoader.libraryFileName());
            assertThat(target).doesNotExist();

            int downloadsBefore = assetDownloads.get();
            Path lib = NativeLibLoader.locateDownloaded();
            assertThat(lib).isNotNull();
            assertThat(lib).isEqualTo(target);
            assertThat(Files.readAllBytes(lib)).isEqualTo(payload);
            assertThat(NativeLibLoader.sha256(lib)).isEqualTo(expectedSha);
            assertThat(assetDownloads.get()).isEqualTo(downloadsBefore + 1);
        } finally {
            clearProps();
        }
    }

    @Test
    void secondCallReusesCacheWithoutDownloading() throws Exception {
        Path cache = tmp.resolve("cache-reuse");
        setProps(cache, expectedSha + "  " + assetName + "\n");
        try {
            Path first = NativeLibLoader.locateDownloaded();
            assertThat(first).isNotNull();
            int downloadsAfterFirst = assetDownloads.get();
            Path second = NativeLibLoader.locateDownloaded();
            assertThat(second).isEqualTo(first);
            // Không request mới nào — dùng cache
            assertThat(assetDownloads.get()).isEqualTo(downloadsAfterFirst);
        } finally {
            clearProps();
        }
    }

    @Test
    void checksumMismatchDeletesFileAndThrows() throws Exception {
        Path cache = tmp.resolve("cache-tamper");
        setProps(cache, "deadbeef".repeat(8) + "  " + assetName + "\n");
        try {
            Path target = cache.resolve(NativeLibLoader.libraryFileName());
            assertThatThrownBy(() -> NativeLibLoader.locateDownloaded())
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("SHA-256");
            assertThat(target).doesNotExist();
            // Không còn file .part nào sót lại
            try (var stream = Files.list(cache)) {
                assertThat(stream.toList()).isEmpty();
            }
        } finally {
            clearProps();
        }
    }

    @Test
    void missingSumsFileFailsClosed() throws Exception {
        Path cache = tmp.resolve("cache-nosums");
        setProps(cache, null); // server không có SHA256SUMS.txt → 404
        try {
            assertThatThrownBy(() -> NativeLibLoader.locateDownloaded())
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("checksum");
            try (var stream = Files.list(cache)) {
                assertThat(stream.toList()).isEmpty();
            }
        } finally {
            clearProps();
        }
    }
}
