package vn.io.devhub.qwen.spring;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.gate.GatedEngine;
import vn.io.devhub.qwen.gate.GateStats;
import vn.io.devhub.qwen.gate.MemoryProbe;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * Health indicator cho Actuator: {@code GET /actuator/health/qwenEngine}.
 * UP khi engine trả được stats; DOWN kèm exception nếu native bridge lỗi.
 *
 * <p>Engine là {@link GatedEngine} thì kèm thêm chỉ số gate (load/run
 * granted/denied, RAM khả dụng hiện tại qua {@link MemoryProbe} mặc định) để
 * chẩn đoán nhanh "lời gọi bị từ chối vì thiếu RAM".</p>
 */
public class QwenEngineHealthIndicator implements HealthIndicator {

    private final QwenEngineSpi engine;

    public QwenEngineHealthIndicator(QwenEngineSpi engine) {
        this.engine = engine;
    }

    @Override
    public Health health() {
        try {
            EngineStats s = engine.stats();
            Health.Builder health = Health.up()
                    .withDetail("engine", s.engine())
                    .withDetail("abiVersion", s.abiVersion())
                    .withDetail("modelLoaded", s.modelLoaded())
                    .withDetail("modelPath", s.modelPath())
                    .withDetail("isa", s.isa())
                    .withDetail("runs", s.runs())
                    .withDetail("avgTokPerSec", s.avgTokPerSec());
            if (engine instanceof GatedEngine gated) {
                GateStats g = gated.gateStats();
                health.withDetail("gate", g.summary())
                        .withDetail("gateLoadsGranted", g.loadsGranted)
                        .withDetail("gateLoadsDenied", g.loadsDeniedLowMem + g.loadsDeniedTimeout)
                        .withDetail("gateRunsGranted", g.runsGranted)
                        .withDetail("gateRunsDenied", g.runsDeniedLowMem + g.runsDeniedTimeout)
                        .withDetail("availableBytes", g.lastAvailableBytes);
            }
            return health.build();
        } catch (Exception e) {
            return Health.down(e).withDetail("engine", engine.name()).build();
        }
    }
}
