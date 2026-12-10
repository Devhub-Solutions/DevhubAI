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
 * platform detection, tên resource, URL tải, bung entry từ jar.
 */
class NativeLibLoaderTest {

    @TempDir
    Path tmp;

    @Test
    void platformMatchesNativesArtifactNaming() {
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
    void nativesJarUrlUsesMavenCentralLayout() {
        String url = NativeLibLoader.nativesJarUrl();
        String artifact = "devhubai-natives-" + NativeLibLoader.platform();
        String v = NativeLibLoader.sdkVersion();
        assertThat(url).isEqualTo("https://repo1.maven.org/maven2/vn/io/devhub/"
                + artifact + "/" + v + "/" + artifact + "-" + v + ".jar");
    }

    @Test
    void repositoryBaseSupportsMirrorOverride() {
        String original = System.getProperty("devhubai.natives.repo");
        try {
            System.setProperty("devhubai.natives.repo", "https://nexus.example.vn/repository/maven-public/");
            assertThat(NativeLibLoader.repositoryBase())
                    .isEqualTo("https://nexus.example.vn/repository/maven-public");
            // URL tải cũng phải đổi theo mirror
            assertThat(NativeLibLoader.nativesJarUrl()).startsWith(
                    "https://nexus.example.vn/repository/maven-public/vn/io/devhub/");
        } finally {
            if (original == null) {
                System.clearProperty("devhubai.natives.repo");
            } else {
                System.setProperty("devhubai.natives.repo", original);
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
    void explainFailureListsAllOptions() {
        String msg = NativeLibLoader.explainFailure("UnsatisfiedLinkError mô phỏng");
        assertThat(msg).contains("devhubai-natives-" + NativeLibLoader.platform());
        assertThat(msg).contains(NativeLibLoader.bundledResourcePath());
        assertThat(msg).contains("QRS_LIB_PATH");
        assertThat(msg).contains("maven.org");
    }

    @Test
    void describeResolutionOrderHasFourSteps() {
        assertThat(NativeLibLoader.describeResolutionOrder()).hasSize(4);
    }
}
