package vn.io.devhub.qwen.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Danh mục model ({@link ModelSpec}) mà SDK biết cách tải — dữ liệu tĩnh
 * trong classpath, KHÔNG tải weights lúc import: khởi tạo catalog chỉ là
 * put vài object vào map, không có mạng, không có I/O. Việc tải thực sự chỉ
 * diễn ra khi gọi tường minh {@link ModelManager#ensureDownloaded}
 * hoặc {@code QwenRuntime#switchModel}.
 *
 * <p>Catalog sẵn có là hai bản Q4_K_M đã kiểm thử trong dự án (số liệu đo
 * thật, xem {@code docs/MEMORY_GATE.md} và báo cáo kiểm thử):</p>
 * <ul>
 *   <li>{@code qwen3-0.6b-q4km} — 484,2 MB, peak RSS ~1,67 GB: baseline máy edge;</li>
 *   <li>{@code qwen3-1.7b-q4km} — 1,28 GB, peak RSS ~2,92 GB: cần RAM ≥ 4 GB,
 *       chỉ chạy 1 model/1 run đồng thời.</li>
 * </ul>
 *
 * <p>Model riêng tư của dự án: {@code ModelCatalog.register(spec)} lúc khởi
 * động ứng dụng (hoặc đọc danh sách từ config riêng) — mọi API của
 * {@link ModelManager}/{@code QwenRuntime} nhận id string nên call site không
 * cần đổi khi thêm model.</p>
 */
public final class ModelCatalog {

    /** Qwen3-0.6B-Q4_K_M — lmstudio-community, file 484,219,808 B (461.7 MiB). */
    public static final ModelSpec QWEN3_0_6B_Q4_K_M = ModelSpec
            .builder("qwen3-0.6b-q4km", "Qwen3-0.6B-Q4_K_M.gguf",
                    "https://huggingface.co/lmstudio-community/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf")
            .displayName("Qwen3 0.6B (Q4_K_M)")
            .sizeBytes(484_219_808L)
            .description("Baseline edge ~0.46 GiB; peak RSS ~1.67 GB — dùng được trên máy 4 GB.")
            .build();

    /**
     * Qwen3-1.7B-Q4_K_M — bartowski, file 1,282,439,584 B; SHA-256 tính trực
     * tiếp trên bản đã tải và chạy kiểm thử E2E trong dự án (đợt 2).
     */
    public static final ModelSpec QWEN3_1_7B_Q4_K_M = ModelSpec
            .builder("qwen3-1.7b-q4km", "Qwen3-1.7B-Q4_K_M.gguf",
                    "https://huggingface.co/bartowski/Qwen_Qwen3-1.7B-GGUF/resolve/main/Qwen_Qwen3-1.7B-Q4_K_M.gguf")
            .displayName("Qwen3 1.7B (Q4_K_M)")
            .sizeBytes(1_282_439_584L)
            .sha256Hex("72c5c3cb38fa32d5256e2fe30d03e7a64c6c79e668ad84057e3bd66e250b24fb")
            .description("Model chính của dự án ~1.19 GiB; peak RSS ~2.92 GB — chỉ 1 model/1 run trên máy 4 GB.")
            .build();

    private static final Map<String, ModelSpec> SPECS = new LinkedHashMap<>();

    static {
        register(QWEN3_0_6B_Q4_K_M);
        register(QWEN3_1_7B_Q4_K_M);
    }

    private ModelCatalog() {}

    /** Đăng ký model riêng; trùng id là lỗi lập trình (fail-fast). */
    public static synchronized void register(ModelSpec spec) {
        Objects.requireNonNull(spec, "spec");
        ModelSpec old = SPECS.putIfAbsent(spec.id(), spec);
        if (old != null && old != spec) {
            throw new IllegalStateException("Model id đã tồn tại trong catalog: " + spec.id());
        }
    }

    /** Xoá đăng ký (chỉ dùng trong test). */
    static synchronized void unregister(String id) {
        SPECS.remove(id);
    }

    /** Tìm theo id; thiếu → {@code QwenFfmException(ERR_MODEL_NOT_FOUND)} với gợi ý id hiện có. */
    public static synchronized ModelSpec byId(String id) {
        ModelSpec spec = SPECS.get(id == null ? "" : id.trim());
        if (spec == null) {
            throw new vn.io.devhub.qwen.api.QwenFfmException(
                    vn.io.devhub.qwen.api.ErrorCodes.ERR_MODEL_NOT_FOUND,
                    "Không có model id \"" + id + "\" trong catalog. Hiện có: " + String.join(", ", SPECS.keySet())
                            + ". Dùng ModelCatalog.register(...) để thêm model riêng.");
        }
        return spec;
    }

    /** Tìm theo id, không tìm thấy trả null (tiện cho config tuỳ chọn). */
    public static synchronized ModelSpec byIdOrNull(String id) {
        return SPECS.get(id == null ? "" : id.trim());
    }

    /** Danh sách id theo thứ tự đăng ký (LinkedHashSet giữ thứ tự). */
    public static synchronized Set<String> ids() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(SPECS.keySet()));
    }

    /** Tất cả spec theo thứ tự đăng ký (unmodifiable). */
    public static synchronized List<ModelSpec> all() {
        return List.copyOf(new ArrayList<>(SPECS.values()));
    }

    /** Đã đăng ký model id này chưa. */
    public static synchronized boolean contains(String id) {
        return SPECS.containsKey(id == null ? "" : id.trim());
    }
}
