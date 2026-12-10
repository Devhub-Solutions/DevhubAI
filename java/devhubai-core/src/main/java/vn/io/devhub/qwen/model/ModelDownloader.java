package vn.io.devhub.qwen.model;

import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.QwenFfmException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Bộ tải HTTP cho model GGUF — dùng {@link java.net.http.HttpClient} của JDK
 * nên SDK KHÔNG kéo thêm dependency runtime nào (quan trọng khi đóng gói lên
 * Maven Central cho dự án dùng ở nhiều nơi).
 *
 * <p>Đặc tính:</p>
 * <ul>
 *   <li><b>Resume:</b> nếu có file {@code .part} từ lần tải dở, gửi header
 *       {@code Range: bytes=<n>-}; server trả 206 thì nối tiếp vào file cũ,
 *       trả 200 thì ghi đè từ đầu. Băng thông tải lại 1.28 GB vì mạng rớt
 *       giữa chừng được tiết kiệm tối đa.</li>
 *   <li><b>Retry:</b> tối đa {@code maxAttempts} lần thử, mỗi lần lỗi giữ
 *       nguyên {@code .part} để lần sau resume; nghỉ backoff tăng dần.</li>
 *   <li><b>Xác minh:</b> sau khi đủ byte: kiểm tra kích thước công bố
 *       (nếu có), rồi SHA-256 stream (nếu catalog công bố hash). Lệch → xoá
 *       file, ném {@code QwenFfmException(ERR_MODEL_VERIFY)} — không bao giờ
 *       để file nghi ngờ hỏng thành READY.</li>
 *   <li><b>Atomic:</b> ghi vào {@code .part}, xong mới move atomically sang
 *       file cuối; tiến trình khác quan sát chỉ thấy hai trạng thái sạch:
 *       READY hoặc không có file.</li>
 * </ul>
 */
public final class ModelDownloader {

    /** Kích thước buffer đọc stream (64 KiB — vừa cache CPU, gọi progress đều). */
    static final int BUFFER_SIZE = 64 * 1024;

    private final HttpClient http;
    private final int maxAttempts;
    private final long connectTimeoutMs;
    private final long readTimeoutMs;
    private final long backoffBaseMs;

    public ModelDownloader() {
        this(3, 20_000, 120_000, 1_000);
    }

    public ModelDownloader(int maxAttempts, long connectTimeoutMs, long readTimeoutMs, long backoffBaseMs) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts phải >= 1");
        this.maxAttempts = maxAttempts;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.backoffBaseMs = backoffBaseMs;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
    }

    /**
     * Tải {@code spec} về {@code finalFile}, ghi tạm vào {@code partialFile}.
     * Đã đảm bảo thư mục cha tồn tại trước khi gọi (ModelManager lo).
     *
     * @throws QwenFfmException ERR_MODEL_DOWNLOAD (mạng/HTTP) hoặc
     *         ERR_MODEL_VERIFY (size/hash lệch) — file hỏng đã được dọn.
     */
    public void download(ModelSpec spec, Path finalFile, Path partialFile, DownloadProgress progress) {
        DownloadProgress cb = progress == null ? DownloadProgress.none() : progress;
        List<String> urls = new java.util.ArrayList<>();
        urls.add(spec.url());
        urls.addAll(spec.mirrors());

        IOException lastError = null;
        int attempt = 0;
        while (attempt < maxAttempts) {
            attempt++;
            String chosen = urls.get((attempt - 1) % urls.size()); // xoay vòng qua mirror
            try {
                cb.onPhase(DownloadProgress.Phase.CONNECTING,
                        chosen + (attempt > 1 ? " (lần thử " + attempt + "/" + maxAttempts + ")" : ""));
                doDownloadOnce(spec, chosen, finalFile, partialFile, cb);
                cb.onPhase(DownloadProgress.Phase.COMPLETED, finalFile.toString());
                return; // thành công
            } catch (IOException e) {
                lastError = e;
                if (attempt < maxAttempts) {
                    cb.onRetry(attempt, maxAttempts, e.getMessage());
                    sleepBackoff(attempt);
                }
            } catch (RuntimeException e) {
                // lỗi xác minh / lập trình: không retry, dọn file rồi ném
                deleteQuietly(finalFile);
                deleteQuietly(partialFile);
                throw e;
            }
        }
        throw new QwenFfmException(ErrorCodes.ERR_MODEL_DOWNLOAD,
                "Tải model thất bại sau " + maxAttempts + " lần thử: " + spec.id()
                        + " — lỗi cuối: " + (lastError == null ? "không rõ" : lastError.getMessage())
                        + ". Giữ lại file .part để lần sau resume: " + partialFile);
    }

    // ------------------------------------------------------------------ internals

    private void doDownloadOnce(ModelSpec spec, String url, Path finalFile, Path partialFile,
                                DownloadProgress cb) throws IOException {
        long existing = Files.isRegularFile(partialFile) ? Files.size(partialFile) : 0;

        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(readTimeoutMs))
                .GET();
        if (existing > 0 && spec.sizeBytes() > 0 && existing < spec.sizeBytes()) {
            req.header("Range", "bytes=" + existing + "-");
        } else {
            existing = 0; // không biết tổng dung lượng → không dám resume (server có thể đổi file)
        }

        HttpResponse<InputStream> resp;
        try {
            resp = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Thread bị gián đoạn trong khi tải model", e);
        }

        if (resp.statusCode() != 200 && resp.statusCode() != 206) {
            try (InputStream ignored = resp.body()) { /* đóng connection */ }
            throw new IOException("HTTP " + resp.statusCode() + " từ " + url);
        }

        boolean resumed = resp.statusCode() == 206 && existing > 0;
        long already = resumed ? existing : 0;
        // server không tôn trọng Range → xoá .part, tải lại từ đầu
        if (!resumed && existing > 0) {
            deleteQuietly(partialFile);
        }
        if (spec.sizeBytes() > 0 && already >= spec.sizeBytes()) {
            deleteQuietly(partialFile); // đã đủ theo công bố (trường hợp hi hữu)
        }

        Files.createDirectories(partialFile.getParent());
        long total = spec.sizeBytes() > 0 ? spec.sizeBytes() : headerLong(resp, "content-length", -1);
        if (total > 0 && resumed) total = already + total; // 206: content-length là phần còn lại

        cb.onPhase(DownloadProgress.Phase.DOWNLOADING,
                (resumed ? "resume từ byte " + already + " — " : "") + "về " + partialFile.getFileName());

        try (InputStream in = resp.body();
             OutputStream out = resumed
                     ? Files.newOutputStream(partialFile, java.nio.file.StandardOpenOption.CREATE,
                             java.nio.file.StandardOpenOption.APPEND)
                     : Files.newOutputStream(partialFile, java.nio.file.StandardOpenOption.CREATE,
                             java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] buf = new byte[BUFFER_SIZE];
            long done = already;
            long t0 = System.nanoTime();
            while (true) {
                int n = in.read(buf);
                if (n < 0) break;
                out.write(buf, 0, n);
                done += n;
                cb.onProgress(done, total);
            }
            out.flush();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (ms > 0) {
                cb.onProgress(done, total); // chốt số cuối
            }
        }

        long actual = Files.size(partialFile);
        if (spec.sizeBytes() > 0 && actual != spec.sizeBytes()) {
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_VERIFY, String.format(Locale.ROOT,
                    "Kích thước tải về lệch nguồn công bố: file %s byte, catalog %s byte (%s). "
                            + "File .part được giữ để resume — hoặc xoá và tải lại bằng ModelManager.reDownload.",
                    actual, spec.sizeBytes(), spec.id()));
        }

        // Xác minh hash TRƯỚC khi move atomically sang file cuối
        if (spec.sha256Hex() != null) {
            cb.onPhase(DownloadProgress.Phase.VERIFYING, "SHA-256 " + partialFile.getFileName());
            String actualHash = sha256(partialFile);
            if (!actualHash.equalsIgnoreCase(spec.sha256Hex())) {
                deleteQuietly(partialFile);
                throw new QwenFfmException(ErrorCodes.ERR_MODEL_VERIFY, String.format(Locale.ROOT,
                        "SHA-256 không khớp nguồn công bố cho %s: thực tế %s, công bố %s. "
                                + "File đã bị xoá — kiểm tra mirror/mạng rồi tải lại.",
                        spec.id(), actualHash, spec.sha256Hex()));
            }
        }

        // Move atomically:READY chỉ xuất hiện khi file hoàn chỉnh
        try {
            Files.move(partialFile, finalFile, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(partialFile, finalFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Bỏ retry khi lỗi là QwenFfmException (xác minh) — đã xử lý ở download(). */
    private static long headerLong(HttpResponse<?> resp, String name, long dflt) {
        return resp.headers().firstValueAsLong(name).orElse(dflt);
    }

    private void sleepBackoff(int attempt) {
        long ms = backoffBaseMs * (1L << Math.min(attempt - 1, 5)); // 1s, 2s, 4s…
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_DOWNLOAD, "Thread bị gián đoạn khi chờ thử lại", e);
        }
    }

    private static void deleteQuietly(Path p) {
        if (p == null) return;
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // không xoá được (file bị khóa?) — lần tải sau sẽ truncate/ghi đè
        }
    }

    // ------------------------------------------------------------------ tiện ích public

    /**
     * SHA-256 hex của file (stream, không load cả file vào RAM — an toàn cho
     * file 1+ GB). Dùng cho lệnh {@code verify} và xác minh sau khi tải.
     */
    public static String sha256(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK không có SHA-256?", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[BUFFER_SIZE];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
