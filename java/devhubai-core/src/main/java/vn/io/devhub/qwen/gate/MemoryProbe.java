package vn.io.devhub.qwen.gate;

/**
 * Nguồn đọc bộ nhớ khả dụng của máy (byte). Tách interface để test có thể
 * inject giá trị giả (RAM thấp/bận) mà không đụng tới hệ điều hành thật.
 *
 * <p>Triển khai mặc định: {@link SystemMemory} đọc {@code MemAvailable} từ
 * {@code /proc/meminfo} (Linux) với cache ngắn, fallback về
 * {@code OperatingSystemMXBean.getFreePhysicalMemorySize()} trên OS khác.</p>
 */
@FunctionalInterface
public interface MemoryProbe {

    /** Số byte RAM khả dụng tại thời điểm đọc. */
    long availableBytes();
}
