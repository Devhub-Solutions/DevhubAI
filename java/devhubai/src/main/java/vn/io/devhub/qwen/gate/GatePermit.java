package vn.io.devhub.qwen.gate;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phép đi qua gate — đóng gói việc trả slot/permit về gate. Dùng với
 * try-with-resources; {@link #close()} idempotent (gọi nhiều lần chỉ trả
 * một lần).
 *
 * <pre>
 * try (GatePermit p = gate.beginRun()) {
 *     // gọi native — đã được đảm bảo "đủ RAM + đúng lượt"
 * }
 * // ra khỏi khối: permit tự trả, thread sau được vào
 * </pre>
 */
public final class GatePermit implements AutoCloseable {

    static final GatePermit NOOP = new GatePermit(() -> {});

    private final Runnable releaseAction;
    private final AtomicBoolean released = new AtomicBoolean(false);

    GatePermit(Runnable releaseAction) {
        this.releaseAction = releaseAction;
    }

    /** Trả permit về gate (idempotent — an toàn gọi lặp). */
    @Override
    public void close() {
        if (released.compareAndSet(false, true)) {
            releaseAction.run();
        }
    }
}
