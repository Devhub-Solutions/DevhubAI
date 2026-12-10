package vn.io.devhub.qwen.gate;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Đọc bộ nhớ khả dụng thật của máy — dùng làm {@link MemoryProbe} mặc định
 * của gate.
 *
 * <p>Thứ tự nguồn đọc:</p>
 * <ol>
 *   <li>{@code /proc/meminfo} → {@code MemAvailable} (Linux: kể cả cache có thể
 *       thu hồi — sát với điều kiện thực sự chạy được model hơn "free");</li>
 *   <li>{@code com.sun.management.OperatingSystemMXBean#getFreePhysicalMemorySize()}
 *       (macOS/Windows);</li>
 *   <li>Nếu cả hai không đọc được → trả {@code Long.MAX_VALUE} (fail-open:
 *       không chặn gọi — quy tắc an toàn "không đo được thì không khoá vô cớ",
 *       đã ghi trong docs/MEMORY_GATE.md).</li>
 * </ol>
 *
 * <p>Cache kết quả 400 ms để đỡ tốn I/O khi nhiều thread gọi đồng thời — gate
 * chỉ cần độ phân giải "đủ / không đủ", không cần con số thời gian thực.</p>
 */
public final class SystemMemory implements MemoryProbe {

    private static final long CACHE_TTL_MS = 400;
    private static final SystemMemory INSTANCE = new SystemMemory();

    private final com.sun.management.OperatingSystemMXBean osBean;
    private volatile long cachedBytes = Long.MIN_VALUE; // MIN_VALUE = chưa đọc lần nào
    private volatile long cachedAtMs = Long.MIN_VALUE;

    private SystemMemory() {
        this.osBean = ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);
    }

    /** Instance dùng chung JVM (không trạng thái ngoài cache TTL). */
    public static SystemMemory instance() {
        return INSTANCE;
    }

    @Override
    public long availableBytes() {
        long nowMs = System.nanoTime() / 1_000_000L;
        long cached = cachedBytes;
        long atMs = cachedAtMs;
        if (cached != Long.MIN_VALUE && nowMs - atMs < CACHE_TTL_MS) {
            return cached;
        }
        long fresh = readFresh();
        cachedBytes = fresh;
        cachedAtMs = nowMs;
        return fresh;
    }

    private long readFresh() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
                if (line.startsWith("MemAvailable:")) {
                    String[] parts = line.trim().split("\\s+");
                    // đơn vị kB (kilobyte nhị phân 1024) — chuẩn procfs
                    return Long.parseLong(parts[1]) * 1024L;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // rơi xuống nguồn kế tiếp
        }
        if (osBean != null) {
            long free = osBean.getFreePhysicalMemorySize();
            if (free >= 0) {
                return free;
            }
        }
        return Long.MAX_VALUE; // fail-open: không đo được thì không chặn
    }
}
