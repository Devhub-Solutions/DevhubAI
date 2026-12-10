package vn.io.devhub.qwen.model;

import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.QwenFfmException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kiểm thử {@link ModelManager} + {@link ModelDownloader} + {@link ModelRepository}
 * với HTTP server cục bộ (không cần mạng thật):
 * tải lần đầu → lần sau skip; resume .part; checksum lệch; retry; xoá; verify.
 */
class ModelManagerHttpTest {

    private static final int PAYLOAD_SIZE = 256 * 1024; // 256 KB — đủ nhỏ, đủ đường test resume

    @TempDir
    Path tempDir;

    private HttpServer server;
    private final AtomicInteger requestCount = new AtomicInteger();
    private final ConcurrentLinkedQueue<String> rangeHeaders = new ConcurrentLinkedQueue<>();
    private final AtomicInteger failFirstN = new AtomicInteger(); // trả 500 cho N request đầu
    private byte[] payload;
    private String payloadHash;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        payload = new byte[PAYLOAD_SIZE];
        for (int i = 0; i < PAYLOAD_SIZE; i++) payload[i] = (byte) (i * 31);
        payloadHash = sha256(payload);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/model.bin", exchange -> {
            int n = requestCount.incrementAndGet();
            String range = exchange.getRequestHeaders().getFirst("Range");
            if (range != null) rangeHeaders.add(range);

            if (failFirstN.get() > 0 && n <= failFirstN.get()) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }

            long start = 0;
            if (range != null && range.matches("bytes=\\d+-.*")) {
                start = Long.parseLong(range.substring("bytes=".length(), range.indexOf('-')));
            }
            int len = payload.length - (int) start;
            exchange.getResponseHeaders().add("Content-Length", Integer.toString(len));
            exchange.sendResponseHeaders(start > 0 ? 206 : 200, len);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload, (int) start, len);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/model.bin";
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private ModelSpec spec() {
        return ModelSpec.builder("test-model", "model.bin", baseUrl)
                .sizeBytes(PAYLOAD_SIZE)
                .sha256Hex(payloadHash)
                .build();
    }

    private ModelManager manager() {
        return new ModelManager(new ModelRepository(tempDir.resolve("models")));
    }

    // ------------------------------------------------------------ tải lazy: lần 2 skip

    @Test
    void ensureDownloaded_tải_một_lần_rồi_skip() {
        ModelManager mgr = manager();
        ModelSpec s = spec();

        assertThat(mgr.status(s)).isEqualTo(ModelStatus.NOT_DOWNLOADED);

        var phases = new ConcurrentLinkedQueue<DownloadProgress.Phase>();
        Path p1 = mgr.ensureDownloaded(s, new DownloadProgress() {
            @Override public void onProgress(long done, long total) {}
            @Override public void onPhase(DownloadProgress.Phase ph, String d) { phases.add(ph); }
        });

        assertThat(p1).exists().hasBinaryContent(payload);
        assertThat(mgr.status(s)).isEqualTo(ModelStatus.READY);
        assertThat(requestCount.get()).isEqualTo(1);
        assertThat(phases).contains(DownloadProgress.Phase.COMPLETED).doesNotContain(DownloadProgress.Phase.SKIPPED);

        // lần 2: không một byte nào qua mạng
        var phases2 = new ConcurrentLinkedQueue<DownloadProgress.Phase>();
        Path p2 = mgr.ensureDownloaded(s, new DownloadProgress() {
            @Override public void onProgress(long done, long total) {}
            @Override public void onPhase(DownloadProgress.Phase ph, String d) { phases2.add(ph); }
        });
        assertThat(p2).isEqualTo(p1);
        assertThat(phases2).containsExactly(DownloadProgress.Phase.SKIPPED);
        assertThat(requestCount.get()).isEqualTo(1);
        assertThat(mgr.diskUsageBytes()).isEqualTo(PAYLOAD_SIZE);
    }

    // ------------------------------------------------------------ resume file .part

    @Test
    void resume_từ_file_part_khi_mạng_đứt_giữa_chừng() throws IOException {
        ModelManager mgr = manager();
        ModelSpec s = spec();
        ModelRepository repo = mgr.repository();

        // mô phỏng tải dở: đã có 100 KB đầu trong .part
        Path part = repo.partialFile(s);
        Files.createDirectories(part.getParent());
        Files.write(part, java.util.Arrays.copyOfRange(payload, 0, 100_000));

        Path p = mgr.ensureDownloaded(s);
        assertThat(p).hasBinaryContent(payload);
        assertThat(Files.exists(part)).isFalse(); // đã move sang file cuối
        assertThat(rangeHeaders).isNotEmpty();
        assertThat(rangeHeaders.peek()).isEqualTo("bytes=100000-"); // resume đúng chỗ
        assertThat(p).hasBinaryContent(payload);
    }

    // ------------------------------------------------------------ checksum lệch → xoá, không READY

    @Test
    void checksum_lệch_bị_từ_chối_và_dọn_file() {
        ModelManager mgr = manager();
        ModelSpec bad = ModelSpec.builder("bad-model", "model.bin", baseUrl)
                .sizeBytes(PAYLOAD_SIZE)
                .sha256Hex("0".repeat(64)) // hash sai 100%
                .build();

        assertThatThrownBy(() -> mgr.ensureDownloaded(bad))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_VERIFY));

        assertThat(mgr.status(bad)).isEqualTo(ModelStatus.NOT_DOWNLOADED); // file cuối không xuất hiện
        assertThat(Files.exists(mgr.repository().partialFile(bad))).isFalse();
    }

    // ------------------------------------------------------------ server lỗi → retry rồi thành công

    @Test
    void server_lỗi_tạm_thời_được_retry() {
        ModelManager mgr = manager();
        failFirstN.set(2); // 2 request đầu trả 500
        Path p = mgr.ensureDownloaded(spec());
        assertThat(p).hasBinaryContent(payload);
        assertThat(requestCount.get()).isEqualTo(3); // 500, 500, 200
    }

    @Test
    void server_lỗi_hết_số_lần_thử_báo_ERR_MODEL_DOWNLOAD() {
        ModelManager mgr = manager();
        failFirstN.set(99); // luôn lỗi
        assertThatThrownBy(() -> mgr.ensureDownloaded(spec()))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_DOWNLOAD));
    }

    // ------------------------------------------------------------ size lệch nguồn công bố

    @Test
    void size_lệch_công_bố_bị_từ_chối() {
        ModelManager mgr = manager();
        ModelSpec wrong = ModelSpec.builder("wrong-size", "model.bin", baseUrl)
                .sizeBytes(PAYLOAD_SIZE + 1) // công bố sai 1 byte
                .build();
        assertThatThrownBy(() -> mgr.ensureDownloaded(wrong))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_VERIFY));
    }

    // ------------------------------------------------------------ dọn dẹp

    @Test
    void delete_giải_phóng_đúng_byte_và_trạng_thái_quay_về() {
        ModelManager mgr = manager();
        ModelSpec s = spec();
        mgr.ensureDownloaded(s);

        long freed = mgr.delete(s);
        assertThat(freed).isEqualTo(PAYLOAD_SIZE);
        assertThat(mgr.status(s)).isEqualTo(ModelStatus.NOT_DOWNLOADED);
        assertThat(mgr.localPath(s)).isNull();
    }

    @Test
    void reDownload_force_tải_lại_từ_đầu() throws IOException {
        ModelManager mgr = manager();
        ModelSpec s = spec();
        Path p = mgr.ensureDownloaded(s);

        // người dùng "làm hỏng" file trên đĩa
        Files.writeString(p, "corrupted!", StandardCharsets.UTF_8);
        assertThat(mgr.isDownloaded(s)).isFalse(); // size lệch → PARTIAL, không còn READY

        Path rep = mgr.reDownload(s, DownloadProgress.none());
        assertThat(rep).hasBinaryContent(payload);
        assertThat(mgr.isDownloaded(s)).isTrue();
    }

    @Test
    void deleteAll_xoá_sạch_toàn_bộ_cache() {
        ModelManager mgr = manager();
        mgr.ensureDownloaded(spec());
        mgr.ensureDownloaded(ModelSpec.builder("other-model", "model.bin", baseUrl).sizeBytes(PAYLOAD_SIZE).build());

        long freed = mgr.deleteAll();
        assertThat(freed).isEqualTo(2L * PAYLOAD_SIZE);
        assertThat(mgr.downloadedIds()).isEmpty();
    }

    // ------------------------------------------------------------ verify + file cục bộ

    @Test
    void verify_trả_hash_và_bat_loi_file_bi_sua() throws IOException {
        ModelManager mgr = manager();
        ModelSpec s = spec();
        mgr.ensureDownloaded(s);

        String hash = mgr.verify(s);
        assertThat(hash).isEqualTo(payloadHash); // khớp catalog

        // sửa 1 byte → verify phải bắt
        try (OutputStream out = Files.newOutputStream(mgr.localPath(s),
                java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] tampered = payload.clone();
            tampered[7] ^= 0xFF;
            out.write(tampered);
        }
        assertThatThrownBy(() -> mgr.verify(s))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_VERIFY));
    }

    @Test
    void verify_model_chưa_tải_báo_ERR_MODEL_NOT_FOUND() {
        ModelManager mgr = manager();
        assertThatThrownBy(() -> mgr.verify(spec()))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_NOT_FOUND));
    }

    @Test
    void requireLocalFile_kiểm_tra_tồn_tại_không_tải() throws IOException {
        Path local = tempDir.resolve("sẵn-sẵn.gguf");
        Files.write(local, payload);
        assertThat(ModelManager.requireLocalFile(local)).isEqualTo(local.toAbsolutePath().normalize());

        assertThatThrownBy(() -> ModelManager.requireLocalFile(tempDir.resolve("không-tồn-tại.gguf")))
                .isInstanceOf(QwenFfmException.class)
                .satisfies(e -> assertThat(((QwenFfmException) e).code())
                        .isEqualTo(ErrorCodes.ERR_MODEL_NOT_FOUND));
    }

    // ------------------------------------------------------------ repository chi tiết

    @Test
    void repository_partial_và_downloadedIds() throws IOException {
        ModelRepository repo = new ModelRepository(tempDir.resolve("r2"));
        ModelSpec s = spec();
        assertThat(repo.status(s)).isEqualTo(ModelStatus.NOT_DOWNLOADED);

        Files.createDirectories(repo.modelDir(s));
        Files.write(repo.partialFile(s), new byte[10]);
        assertThat(repo.status(s)).isEqualTo(ModelStatus.PARTIAL); // chỉ có .part
        assertThat(repo.downloadedIds()).containsExactly("test-model");

        Files.write(repo.modelFile(s), payload);
        assertThat(repo.status(s)).isEqualTo(ModelStatus.READY);
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
