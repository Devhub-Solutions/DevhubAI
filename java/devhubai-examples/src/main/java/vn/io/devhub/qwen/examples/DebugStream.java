package vn.io.devhub.qwen.examples;

import vn.io.devhub.qwen.api.GenParams;
import vn.io.devhub.qwen.api.RustConfig;
import vn.io.devhub.qwen.rust.QwenRustCore;
import vn.io.devhub.qwen.rust.QwenRustEngine;

import java.nio.file.Path;

/** Debug stream upcall: đếm token, bắt exception, in rc + cancelled. */
public final class DebugStream {
    public static void main(String[] args) throws Exception {
        String lib = args.length > 0 ? args[0] : System.getenv("QRS_LIB_PATH");
        QwenRustCore core = QwenRustCore.load(Path.of(lib));
        try (QwenRustEngine engine = new QwenRustEngine(core,
                RustConfig.builder().engine("reference").sim(0, 0, 24).build())) {
            engine.loadModel(Path.of("stub:debug"));
            int[] count = {0};
            try {
                var session = engine.generateStream("debug stream",
                        GenParams.builder().seed(7).maxTokens(6).build(),
                        token -> {
                            count[0]++;
                            System.out.println("token#" + count[0] + " = [" + token + "]");
                            return true;
                        });
                System.out.println("rc OK; tokens=" + count[0]
                        + " cancelled=" + session.cancelled()
                        + " text=[" + session.text() + "]");
            } catch (Throwable t) {
                System.out.println("THROWN: " + t);
                t.printStackTrace(System.out);
            }
        }
    }
}
