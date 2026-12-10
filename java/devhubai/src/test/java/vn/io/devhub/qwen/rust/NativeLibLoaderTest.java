package vn.io.devhub.qwen.rust;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit test cho {@link NativeLibLoader} — không cần thư viện native thật:
 * platform detection, tên resource, tên/URL asset trên GitHub Release, parse
 * SHA256SUMS, bung entry từ jar.
 */
class NativeLibLoaderTest {

    @TempDir
    Path tmp;

    @Test
    void platformMatchesReleaseAssetNaming() {
        String platform = NativeLibLoader.platform();
        assertThat(platform).isIn(
                "linux-x86_64", "linux-aarch64", "macos-x86_64", "macos-aarch64", "windows-x86_64");
        // platform = osId + "-" + arch
        String os = System.getProperty("os.name").toLowerCase();
        if (os.contains("win")) {
            assertThat(platform).startsWith("windows-");
        } else if (os.contains("mac") || os.contains("darwin")) {
            assertThat(platform).startsWith("macos-");
        } else {
            assertThat(platform).startsWith("linux-");
        }
    }

    @Test
    void libraryFileNameFollowsOsConvention() {
        String lib = NativeLibLoader.libraryFileName();
        String os = System.getProperty("os.name").toLowerCase();
        if (os.contains("win")) {
            assertThat(lib).isEqualTo("qwen_rs_core.dll");
        } else if (os.contains("mac") || os.contains("darwin")) {
            assertThat(lib).isEqualTo("libqwen_rs_core.dylib");
        } else {
            assertThat(lib).isEqualTo("libqwen_rs_core.so");
        }
    }

    @Test
    void bundledResourcePathUsesPlatformLayout() {
        assertThat(NativeLibLoader.bundledResourcePath())
                .isEqualTo("native/qwen-rs-core/" + NativeLibLoader.platform() + "/"
                        + NativeLibLoader.libraryFileName());
    }

    @Test
    void sdkVersionComesFromFilteredResource() {
        // version.properties được Maven filter với ${project.version} lúc build —
        // KHÔNG hardcode version (bump version không được làm vỡ test).
        String v = NativeLibLoader.sdkVersion();
        assertThat(v).matches("\\d+\\.\\d+\\.\\d+(-SNAPSHOT)?");
        String projectVersion = System.getProperty("project.version");
        if (projectVersion != null && !projectVersion.isBlank()) {
            assertThat(v).isEqualTo(projectVersion);
        }
    }

    @Test
    void releaseAssetNameUsesPlatformAndOsExtension() {
        assertThat(NativeLibLoader.releaseAssetName("linux-x86_64"))
                .isEqualTo("devhubai-native-linux-x86_64.so");
        assertThat(NativeLibLoader.releaseAssetName("linux-aarch64"))
                .isEqualTo("devhubai-native-linux-aarch64.so");
        assertThat(NativeLibLoader.releaseAssetName("macos-x86_64"))
                .isEqualTo("devhubai-native-macos-x86_64.dylib");
        assertThat(NativeLibLoader.releaseAssetName("macos-aarch64"))
                .isEqualTo("devhubai-native-macos-aarch64.dylib");
        assertThat(NativeLibLoader.releaseAssetName("windows-x86_64"))
                .isEqualTo("devhubai-native-windows-x86_64.dll");
    }

    @Test
    void releaseAssetUrlUsesGitHubReleaseLayout() {
        String platform = NativeLibLoader.platform();
        String asset = NativeLibLoader.releaseAssetName(platform);
        String ext = asset.substring(asset.lastIndexOf('.') + 1);
        String url = NativeLibLoader.releaseAssetUrl(platform);
        String v = NativeLibLoader.sdkVersion();
        assertThat(url).isEqualTo("https://github.com/Devhub-Solutions/DevhubAI/releases/download/v"
                + v + "/" + asset);
        // asset = devhubai-native-<platform>.<ext> khớp platform hiện tại
        assertThat(url).endsWith("devhubai-native-" + platform + "." + ext);
    }

    @Test
    void releaseUrlSupportsOverrideWithVersionTemplate() {
        String original = System.getProperty("devhubai.natives.release-url");
        try {
            System.setProperty("devhubai.natives.release-url", "https://mirror.example.vn/dl/v{version}/");
            assertThat(NativeLibLoader.releaseBaseUrl())
                    .isEqualTo("https://mirror.example.vn/dl/v" + NativeLibLoader.sdkVersion());
            // URL tải asset cũng phải đổi theo mirror (không có / thừa)
            assertThat(NativeLibLoader.releaseAssetUrl(NativeLibLoader.platform())).startsWith(
                    "https://mirror.example.vn/dl/v" + NativeLibLoader.sdkVersion()
                            + "/devhubai-native-");
            assertThat(NativeLibLoader.releaseAssetUrl(NativeLibLoader.platform())).doesNotContain("//dl");
        } finally {
            if (original == null) {
                System.clearProperty("devhubai.natives.release-url");
            } else {
                System.setProperty("devhubai.natives.release-url", original);
            }
        }
    }

    @Test
    void extractJarEntryCopiesExactBytes() throws Exception {
        String entry = "native/qwen-rs-core/" + NativeLibLoader.platform() + "/"
                + NativeLibLoader.libraryFileName();
        byte[] payload = "FAKE-NATIVE-PAYLOAD-\u00e0\u1ee5-123".getBytes(StandardCharsets.UTF_8);
        Path jar = tmp.resolve("natives.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(entry));
            out.write(payload);
            out.closeEntry();
        }
        Path target = tmp.resolve("extracted.bin");
        Path result = NativeLibLoader.extractJarEntry(jar, entry, target);
        assertThat(result).isNotNull();
        assertThat(Files.readAllBytes(result)).isEqualTo(payload);
        // Entry không tồn tại → null (không quăng)
        assertThat(NativeLibLoader.extractJarEntry(jar, "native/qwen-rs-core/other/x.so", tmp.resolve("y")))
                .isNull();
    }

    @Test
    void checksumFromSumsContentParsesSha256sumFormat() {
        String asset = NativeLibLoader.releaseAssetName("linux-x86_64");
        String sums = """
                # generated by release workflow
                1111111111111111111111111111111111111111111111111111111111111111  devhubai-native-linux-aarch64.so
                2222222222222222222222222222222222222222222222222222222222222222  %s
                """ .formatted(asset);
        assertThat(NativeLibLoader.checksumFromSumsContent(sums, asset))
                .isEqualTo("2222222222222222222222222222222222222222222222222222222222222222");
        // CRLF + 1 space + '*' marker (sha256sum binary mode) vẫn parse được
        assertThat(NativeLibLoader.checksumFromSumsContent(
                "3333333333333333333333333333333333333333333333333333333333333333 *"
                        + asset + "\r\n", asset))
                .isEqualTo("3333333333333333333333333333333333333333333333333333333333333333");
    }

    @Test
    void checksumFromSumsContentIgnoresBadLinesAndMissingAsset() {
        String sums = """
                zzz (không phải hex)  devhubai-native-linux-x86_64.so
                4444444444444444444444444444444444444444444444444444444444444444  ten-khac.so
                """;
        assertThat(NativeLibLoader.checksumFromSumsContent(sums, "devhubai-native-linux-x86_64.so"))
                .isNull();
        assertThat(NativeLibLoader.checksumFromSumsContent("", "devhubai-native-linux-x86_64.so"))
                .isNull();
        assertThat(NativeLibLoader.checksumFromSumsContent(null, "devhubai-native-linux-x86_64.so"))
                .isNull();
    }

    @Test
    void embeddedChecksumAbsentForDevBuild() {
        // jar SDK dev build không nhúng checksums (CI sinh lúc release) → null,
        // loader sẽ fallback sang SHA256SUMS.txt trên release
        assertThat(NativeLibLoader.embeddedChecksum(NativeLibLoader.platform())).isNull();
    }

    @Test
    void explainFailureListsAllOptions() {
        String msg = NativeLibLoader.explainFailure("UnsatisfiedLinkError mô phỏng");
        assertThat(msg).contains(NativeLibLoader.releaseAssetName(NativeLibLoader.platform()));
        assertThat(msg).contains("Devhub-Solutions/DevhubAI/releases");
        assertThat(msg).contains("SHA256SUMS.txt");
        assertThat(msg).contains("QRS_LIB_PATH");
        assertThat(msg).contains("cache");
    }

    @Test
    void describeResolutionOrderHasFiveSteps() {
        assertThat(NativeLibLoader.describeResolutionOrder()).hasSize(5);
    }
}
