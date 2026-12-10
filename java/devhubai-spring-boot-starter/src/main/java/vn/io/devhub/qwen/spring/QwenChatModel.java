package vn.io.devhub.qwen.spring;

import vn.io.devhub.qwen.api.EngineStats;
import vn.io.devhub.qwen.api.ErrorCodes;
import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.QwenEngineSpi;
import vn.io.devhub.qwen.api.QwenFfmException;
import vn.io.devhub.qwen.api.StreamSession;
import vn.io.devhub.qwen.api.TokenCallback;

/**
 * Facade "Java hưởng trọn" cho ứng dụng Spring: gọi chat thuần string,
 * stream có callback, hoặc lấy thống kê cho giám sát.
 */
public class QwenChatModel {

    private final QwenEngineSpi engine;

    public QwenChatModel(QwenEngineSpi engine) {
        this.engine = engine;
    }

    /** Chat một câu, trả lời bằng text. */
    public String chat(String prompt) {
        return engine.generate(prompt, GenParams.defaults());
    }

    /** Chat với tham số sampling đầy đủ. */
    public String chat(String prompt, GenParams params) {
        return engine.generate(prompt, params);
    }

    /** Stream trả token trực tiếp về callback; trả session tổng kết. */
    public StreamSession chatStream(String prompt, GenParams params, TokenCallback callback) {
        return engine.generateStream(prompt, params, callback);
    }

    /** Huỷ run đang chạy của engine này. */
    public void cancel() {
        engine.cancel();
    }

    public EngineStats stats() {
        return engine.stats();
    }

    public QwenEngineSpi engine() {
        return engine;
    }

    /** Gợi ý xử lý lỗi phổ biến cho caller: huỷ do người dùng thì không phải lỗi. */
    public static boolean isRetryable(QwenFfmException e) {
        return e.isBusy() || e.code() == vn.io.devhub.qwen.api.ErrorCodes.ERR_GENERATION_FAILED;
    }
}
