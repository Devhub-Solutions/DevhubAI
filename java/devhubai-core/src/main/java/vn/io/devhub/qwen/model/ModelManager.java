package vn.io.devhub.qwen.model;

import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.QwenFfmException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Cửa quản lý vòng đời model — lớp UI/CLI/Spring/service gọi vào. Tất cả câu
 * hỏi "model ở đâu, đã tải chưa, tải khi nào, xoá khi nào" đều qua đây:
 *
 * <table>
 *   <tr><th>Nhu cầu</th><th>Lời gọi</th></tr>
 *   <tr><td>Tải nếu cần, có rồi thì dùng luôn (lazy)</td><td>{@link #ensureDownloaded}</td></tr>
 *   <tr><td>Tải trước chủ động (pre-download khi còn mạng)</td><td>{@link #download}</td></tr>
 *   <tr><td>Tải lại từ đầu (file nghi hỏng, đổi nguồn)</td><td>{@link #reDownload}</td></tr>
 *   <tr><td>Dọn dẹp — xoá model khỏi máy</td><td>{@link #delete}</td></tr>
 *   <tr><td>Xoá sạch cache</td><td>{@link #deleteAll}</td></tr>
 *   <tr><td>Kiểm tra file trên đĩa có đúng nguồn công bố</td><td>{@link #verify}</td></tr>
 *   <tr><td>Dùng file cục bộ sẵn có, KHÔNG BAO GIỜ tải</td><td>{@link #requireLocalFile}</td></tr>
 * </table>
 *
 * <p>Cam kết "import thư viện không tải model": tạo {@code ModelManager}
 * (kể cả bean Spring) KHÔNG có I/O nào — chỉ giữ đường dẫn thư mục. Weights
 * chỉ xuống đĩa khi gọi tường minh {@code ensureDownloaded/download}, và chỉ
 * MỘT LẦN cho mỗi máy: từ lần thứ hai là nạp từ đường dẫn cục bộ.</p>
 *
 * <p>An toàn luồng: hai thread cùng gọi {@code ensureDownloaded} cho một id
 * sẽ được tuần tự hoá bằng khóa theo id — người sau thấy file READY là dùng
 * ngay, không tải trùng.</p>
 */
public final class ModelManager {

    private final ModelRepository repo;
    private final ModelDownloader downloader;
    private final Map<String, Object> idLocks = new HashMap<>();

    public ModelManager(ModelRepository repo, ModelDownloader downloader) {
        this.repo = Objects.requireNonNull(repo, "repo");
        this.downloader = Objects.requireNonNull(downloader, "downloader");
    }

    public ModelManager(ModelRepository repo) {
        this(repo, new ModelDownloader());
    }

    /** Manager dùng thư mục mặc định ({@code -Dqwen.model.dir} → env → ~/.cache). */
    public static ModelManager withDefaults() {
        return new ModelManager(ModelRepository.withDefaultRoot());
    }

    /** Repository đang dùng (đường dẫn cache, trạng thái đĩa). */
    public ModelRepository repository() {
        return repo;
    }

    // ------------------------------------------------------------- truy vấn trạng thái

    /** Trạng thái model trên đĩa. */
    public ModelStatus status(ModelSpec spec) {
        return repo.status(spec);
    }

    /** Model đã READY trên đĩa chưa. */
    public boolean isDownloaded(ModelSpec spec) {
        return repo.status(spec).isReady();
    }

    /** Đường dẫn file model nếu READY, ngược lại {@code null}. */
    public Path localPath(ModelSpec spec) {
        return repo.status(spec).isReady() ? repo.modelFile(spec) : null;
    }

    /** Các id đã có thư mục trong cache. */
    public List<String> downloadedIds() {
        return repo.downloadedIds();
    }

    /** Tổng dung lượng đĩa cache chiếm (byte). */
    public long diskUsageBytes() {
        try {
            return repo.diskUsageBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ------------------------------------------------------------- tải về (lazy-first)

    /**
     * Đảm bảo model có mặt trên đĩa: READY → trả đường dẫn ngay (không một
     * byte nào qua mạng); PARTIAL → resume phần còn thiếu; chưa có → tải mới.
     * Đây là "tải nếu cần" dùng cho mọi call site — chỉ khi THIẾU mới chạm
     * mạng, và chỉ mất băng thông đúng một lần cho mỗi máy.
     *
     * @return đường dẫn file GGUF sẵn sàng để {@code engine.loadModel(...)}.
     */
    public Path ensureDownloaded(ModelSpec spec, DownloadProgress progress) {
        Objects.requireNonNull(spec, "spec");
        synchronized (lockFor(spec.id())) {
            ModelStatus st = repo.status(spec);
            if (st.isReady()) {
                if (progress != null) progress.onPhase(DownloadProgress.Phase.SKIPPED,
                        "đã có trong cache: " + repo.modelFile(spec));
                return repo.modelFile(spec);
            }
            if (st == ModelStatus.PARTIAL && Files.isRegularFile(repo.modelFile(spec))) {
                // file cuối sai kích thước → dừng, để reDownload xử lý từ đầu
                deleteQuietly(repo.modelFile(spec));
            }
            downloadLocked(spec, progress == null ? DownloadProgress.none() : progress);
            return repo.modelFile(spec);
        }
    }

    /** Bản rút gọn không quan tâm tiến trình. */
    public Path ensureDownloaded(ModelSpec spec) {
        return ensureDownloaded(spec, DownloadProgress.none());
    }

    /**
     * Tải chủ động (pre-download). {@code force=false}: tương đương
     * {@link #ensureDownloaded} (READY là skip); {@code force=true}: xoá file
     * hiện có và tải lại từ đầu (giữ {@code .part} để resume nếu mạng đứt).
     */
    public Path download(ModelSpec spec, boolean force, DownloadProgress progress) {
        Objects.requireNonNull(spec, "spec");
        synchronized (lockFor(spec.id())) {
            if (!force && repo.status(spec).isReady()) {
                if (progress != null) progress.onPhase(DownloadProgress.Phase.SKIPPED,
                        "đã có trong cache: " + repo.modelFile(spec));
                return repo.modelFile(spec);
            }
            if (force) {
                deleteQuietly(repo.modelFile(spec));
                deleteQuietly(repo.partialFile(spec));
            }
            downloadLocked(spec, progress == null ? DownloadProgress.none() : progress);
            return repo.modelFile(spec);
        }
    }

    /** Tải lại từ đầu bất kể đã có — dùng khi file nghi hỏng hoặc đổi nguồn. */
    public Path reDownload(ModelSpec spec, DownloadProgress progress) {
        return download(spec, true, progress);
    }

    // ------------------------------------------------------------- dọn dẹp

    /**
     * Xoá model khỏi máy (giải phóng đĩa). Lưu ý: chỉ xoá ĐĨA; engine đang
     * nạp model vẫn giữ trong RAM tới khi {@code engine.close()}.
     *
     * @return số byte giải phóng.
     */
    public long delete(ModelSpec spec) {
        Objects.requireNonNull(spec, "spec");
        synchronized (lockFor(spec.id())) {
            try {
                return repo.deleteModel(spec);
            } catch (IOException e) {
                throw new QwenFfmException(ErrorCodes.ERR_MODEL_DOWNLOAD,
                        "Không xoá được model " + spec.id() + ": " + e.getMessage(), e);
            }
        }
    }

    /** Xoá toàn bộ cache. @return tổng byte giải phóng. */
    public long deleteAll() {
        synchronized (idLocks) {
            try {
                return repo.deleteAll();
            } catch (IOException e) {
                throw new QwenFfmException(ErrorCodes.ERR_MODEL_DOWNLOAD,
                        "Không xoá được cache model: " + e.getMessage(), e);
            }
        }
    }

    // ------------------------------------------------------------- xác minh & file cục bộ

    /**
     * Kiểm tra file trên đĩa với nguồn công bố: kích thước + SHA-256 (nếu
     * catalog có hash).
     *
     * @return hash thực tế của file (hex) — khi catalog chưa công bố hash thì
     *         dùng giá trị này để {@code ModelSpec.builder(...).sha256Hex(...)} ghim lại.
     * @throws QwenFfmException ERR_MODEL_NOT_FOUND nếu chưa tải;
     *         ERR_MODEL_VERIFY nếu hash lệch.
     */
    public String verify(ModelSpec spec) {
        Path file = repo.modelFile(spec);
        if (!Files.isRegularFile(file)) {
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_NOT_FOUND,
                    "Model chưa tải về máy: " + spec.id() + " — chạy ensureDownloaded/download trước khi verify.");
        }
        try {
            long actual = Files.size(file);
            if (spec.sizeBytes() > 0 && actual != spec.sizeBytes()) {
                throw new QwenFfmException(ErrorCodes.ERR_MODEL_VERIFY, String.format(
                        "Kích thước file %s lệch nguồn công bố: thực tế %d byte, công bố %d byte. "
                                + "Nên reDownload để tránh nạp file hỏng.",
                        spec.id(), actual, spec.sizeBytes()));
            }
            String hash = ModelDownloader.sha256(file);
            if (spec.sha256Hex() != null && !hash.equalsIgnoreCase(spec.sha256Hex())) {
                throw new QwenFfmException(ErrorCodes.ERR_MODEL_VERIFY, String.format(
                        "SHA-256 của %s trên đĩa (%s) lệch nguồn công bố (%s) — file có thể hỏng; reDownload.",
                        spec.id(), hash, spec.sha256Hex()));
            }
            return hash;
        } catch (IOException e) {
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_DOWNLOAD,
                    "Không đọc được file model " + file + ": " + e.getMessage(), e);
        }
    }

    /**
     * Dùng file cục bộ có sẵn (máy không có mạng, model đã nằm sẵn ở NAS/USB/
     * thư mục khác): chỉ kiểm tra tồn tại và đọc được, KHÔNG tải, KHÔNG chạm
     * cache. Đây là nửa sau của chiến lược "pre-download + load từ đường dẫn
     * cục bộ" — cùng nghi thức với {@code local_files_only=True} bên Hugging Face.
     */
    public static Path requireLocalFile(Path path) {
        Objects.requireNonNull(path, "path");
        Path p = path.toAbsolutePath().normalize();
        if (!Files.isRegularFile(p) || !Files.isReadable(p)) {
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_NOT_FOUND,
                    "File model cục bộ không tồn tại/không đọc được: " + p
                            + " — kiểm tra đường dẫn hoặc tải model bằng ModelManager.ensureDownloaded.");
        }
        return p;
    }

    // ------------------------------------------------------------- internals

    private void downloadLocked(ModelSpec spec, DownloadProgress progress) {
        try {
            repo.ensureDirs();
        } catch (IOException e) {
            throw new QwenFfmException(ErrorCodes.ERR_MODEL_DOWNLOAD,
                    "Không tạo được thư mục model " + repo.root() + ": " + e.getMessage(), e);
        }
        downloader.download(spec, repo.modelFile(spec), repo.partialFile(spec), progress);
    }

    private Object lockFor(String id) {
        synchronized (idLocks) {
            return idLocks.computeIfAbsent(id, k -> new Object());
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // lần tải sau sẽ truncate
        }
    }

    @Override public String toString() {
        return "ModelManager[" + repo + "]";
    }
}
