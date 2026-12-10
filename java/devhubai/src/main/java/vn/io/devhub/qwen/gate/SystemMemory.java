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
        // macOS: free-page của MXBean sai lệch nghiêm trọng (macOS dùng gần hết RAM
        // cho cache — số "free" thực vài trăm MB dù máy rảnh 20 GB). vm_stat cho
        // ước lượng sát Activity Monitor: free + speculative + purgeable.
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("mac") || os.contains("darwin")) {
            Long mac = macAvailableBytes();
            if (mac != null && mac >= 0) {
                return mac;
            }
        }
        if (osBean != null) {
            long free = osBean.getFreePhysicalMemorySize();
            if (free >= 0) {
                return free;
            }
        }
        return Long.MAX_VALUE; // fail-open: không đo được thì không chặn
    }

    /**
     * macOS: đọc {@code /usr/bin/vm_stat}, trả về bytes khả dụng
     * (free + speculative + purgeable) × page size — hoặc {@code null} nếu
     * không chạy được (không phải macOS, timeout) để caller dùng nguồn kế tiếp.
     */
    private static Long macAvailableBytes() {
        try {
            Process p = new ProcessBuilder("/usr/bin/vm_stat").redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder(2048);
            try (var r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            boolean finished = p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return null;
            }
            long bytes = estimateFromVmStat(out.toString());
            return bytes >= 0 ? bytes : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception ignored) {
            return null; // rơi xuống nguồn kế tiếp
        }
    }

    /**
     * Parse output của {@code vm_stat} → bytes khả dụng
     * (free + speculative + purgeable) × page size. Trả {@code -1} nếu output
     * không đúng định dạng. Package-private để unit test không cần máy Mac.
     */
    static long estimateFromVmStat(String vmStatOutput) {
        long pageSize = 4096; // mặc định Intel; M-series ghi rõ trong header (16 KiB)
        long free = -1, speculative = 0, purgeable = 0;
        try {
            for (String line : vmStatOutput.split("\\R")) {
                if (line.startsWith("Mach Virtual Memory Statistics")) {
                    // "Mach Virtual Memory Statistics (page size of 16384 bytes)"
                    var m = java.util.regex.Pattern
                            .compile("page size of (\\d+) bytes").matcher(line);
                    if (m.find()) {
                        pageSize = Long.parseLong(m.group(1));
                    }
                } else if (line.startsWith("Pages free:")) {
                    free = parsePages(line);
                } else if (line.startsWith("Pages speculative:")) {
                    speculative = parsePages(line);
                } else if (line.startsWith("Pages purgeable:")) {
                    purgeable = parsePages(line);
                }
            }
        } catch (RuntimeException e) {
            return -1;
        }
        return free >= 0 ? (free + speculative + purgeable) * pageSize : -1;
    }

    /** "Pages free:        123456." → 123456 */
    private static long parsePages(String line) {
        String tail = line.trim().split("\\s+")[2];
        return Long.parseLong(tail.replace(".", "").replace(",", ""));
    }
}
