package vn.io.devhub.qwen.model;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Quản lý BỐ CỤC đĩa cho model cache — nơi model sinh sống sau khi tải,
 * hoàn toàn tách khỏi package Maven (thư viện nhẹ vài trăm KB, weights nằm
 * ngoài). Bố cục:
 * <pre>
 * &lt;modelDir&gt;/                          ← cấu hình được, không bó cứng
 *   qwen3-1.7b-q4km/
 *     Qwen3-1.7B-Q4_K_M.gguf           ← file cuối (READY)
 *     Qwen3-1.7B-Q4_K_M.gguf.part      ← file tạm khi đang tải (resume)
 *   qwen3-0.6b-q4km/
 *     Qwen3-0.6B-Q4_K_M.gguf
 * </pre>
 *
 * <p>Thứ tự ưu tiên chọn thư mục mặc định (dùng {@link #defaultRoot()}):
 * {@code -Dqwen.model.dir=...} → biến môi trường {@code QWEN_MODEL_DIR} →
 * {@code $XDG_CACHE_HOME/devhubai/models} → {@code ~/.devhubai/models}.
 * Ứng dụng nhúng server (systemd/docker) nên ghi đè bằng property/env cho
 * đúng volume bền vững, tránh cache nằm trong home không tồn tại.</p>
 *
 * <p>Lớp này KHÔNG tải gì xuống mạng — chỉ đọc/ghi/xoá đĩa; tải do
 * {@link ModelDownloader} phụ trách.</p>
 */
public final class ModelRepository {

    private final Path root;

    public ModelRepository(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** Repo trỏ tới thư mục mặc định theo thứ tự ưu tiên ở javadoc lớp. */
    public static ModelRepository withDefaultRoot() {
        return new ModelRepository(defaultRoot());
    }

    /**
     * Thư mục model mặc định: {@code -Dqwen.model.dir} → {@code QWEN_MODEL_DIR}
     * → {@code $XDG_CACHE_HOME/devhubai/models} → {@code ~/.devhubai/models}.
     */
    public static Path defaultRoot() {
        String prop = System.getProperty("qwen.model.dir");
        if (prop != null && !prop.isBlank()) return Path.of(prop.trim());
        String env = System.getenv("QWEN_MODEL_DIR");
        if (env != null && !env.isBlank()) return Path.of(env.trim());
        String xdg = System.getenv("XDG_CACHE_HOME");
        Path base = (xdg != null && !xdg.isBlank()) ? Path.of(xdg.trim()) : Path.of(System.getProperty("user.home"), ".cache");
        return base.resolve("devhubai").resolve("models");
    }

    /** Thư mục gốc cache. */
    public Path root() {
        return root;
    }

    /** Thư mục của model id cụ thể (tạo sẵn nếu chưa có khi gọi {@link #ensureDirs}). */
    public Path modelDir(ModelSpec spec) {
        return root.resolve(spec.id());
    }

    /** Đường dẫn file model cuối (đích của quá trình tải). */
    public Path modelFile(ModelSpec spec) {
        return modelDir(spec).resolve(spec.fileName());
    }

    /** File tạm {@code .part} — nơi ghi khi đang tải, move atomically sang file cuối khi xong. */
    public Path partialFile(ModelSpec spec) {
        return modelFile(spec).resolveSibling(spec.fileName() + ".part");
    }

    /** Tạo cây thư mục cache nếu chưa có. */
    public void ensureDirs() throws IOException {
        Files.createDirectories(root);
    }

    /** Trạng thái của model trên đĩa (xem {@link ModelStatus}). */
    public ModelStatus status(ModelSpec spec) {
        Path file = modelFile(spec);
        boolean finalExists = Files.isRegularFile(file);
        boolean partialExists = Files.isRegularFile(partialFile(spec));
        if (finalExists) {
            try {
                long actual = Files.size(file);
                if (spec.sizeBytes() > 0 && actual != spec.sizeBytes()) {
                    return ModelStatus.PARTIAL; // file cuối sai kích thước → coi là hỏng
                }
                return ModelStatus.READY;
            } catch (IOException e) {
                return ModelStatus.PARTIAL;
            }
        }
        return partialExists ? ModelStatus.PARTIAL : ModelStatus.NOT_DOWNLOADED;
    }

    /** Id các model có thư mục trong cache (dù file chưa READY). */
    public List<String> downloadedIds() {
        List<String> ids = new ArrayList<>();
        if (!Files.isDirectory(root)) return ids;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, Files::isDirectory)) {
            for (Path p : ds) ids.add(p.getFileName().toString());
        } catch (IOException ignored) {
            // root vừa bị xoá song song → coi như rỗng
        }
        Collections.sort(ids);
        return ids;
    }

    /**
     * Xoá model khỏi máy (dọn dẹp): xoá cả thư mục {@code <modelDir>/<id>}
     * gồm file GGUF và file tạm. Model đang được engine nạp vẫn sống trong RAM
     * native tới khi engine đóng — đây là xoá ĐĨA, không phải unload.
     *
     * @return tổng số byte đã giải phóng.
     */
    public long deleteModel(ModelSpec spec) throws IOException {
        return deleteById(spec.id());
    }

    /** Xoá theo id (không cần {@link ModelSpec}) — dùng cho {@link #deleteAll()} và CLI. */
    public long deleteById(String id) throws IOException {
        Path dir = root.resolve(id);
        if (!Files.exists(dir)) return 0;
        long freed = 0;
        try (Stream<Path> walk = Files.walk(dir)) {
            // xoá con trước, thư mục cha sau (reverse order)
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                if (Files.isRegularFile(p)) freed += Files.size(p);
                Files.deleteIfExists(p);
            }
        }
        return freed;
    }

    /** Xoá toàn bộ cache model (dọn máy sạch sẽ). @return tổng byte giải phóng. */
    public long deleteAll() throws IOException {
        long freed = 0;
        for (String id : downloadedIds()) {
            freed += deleteById(id);
        }
        return freed;
    }

    /** Tổng dung lượng đĩa model chiếm (byte) — cho lệnh {@code list}/health. */
    public long diskUsageBytes() throws IOException {
        long total;
        if (!Files.isDirectory(root)) return 0;
        try (Stream<Path> walk = Files.walk(root)) {
            total = walk.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0L; // file biến mất song song khi đang đếm
                }
            }).sum();
        }
        return total;
    }

    @Override public String toString() {
        return "ModelRepository[" + root + "]";
    }
}
