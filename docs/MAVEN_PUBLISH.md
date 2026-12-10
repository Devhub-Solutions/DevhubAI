# Publish devhubai lên Maven Central — qua GitHub Actions

Tọa độ đã chốt của thư viện (chung mẫu FlowSQL — **người dùng chỉ thêm 1 dep**):

| Artifact | GAV | Vai trò |
|---|---|---|
| Parent (POM) | `vn.io.devhub:devhubai-parent:0.1.2` | pom cha — chỉ chứa metadata + profile `central` |
| **SDK — dep duy nhất cho người dùng** | `vn.io.devhub:devhubai:0.1.2` | FFM binding + SPI + memory gate + model manager + Spring Boot 3 auto-config (optional) — jar ~100 KB |

**Native KHÔNG nằm trên Maven Central.** Cdylib mistral.rs nặng ~90 MB/platform —
nhúng 5 platform vào bundle Central (~450 MB) sẽ đốt hạn mức Release Size tháng
của Central Portal (đã xảy ra với 0.1.0 — xem mục 5). Thay vào đó:

- Native 5 platform + `SHA256SUMS.txt` nằm trên **GitHub Release `v{version}`**
  của `Devhub-Solutions/DevhubAI` (host miễn phí, không giới hạn tháng);
- `NativeLibLoader` detect OS/arch → tải asset đúng platform → **kiểm SHA-256**
  (checksum nhúng trong jar tại `META-INF/devhubai/native-checksums.properties`,
  fallback fetch `SHA256SUMS.txt` trên cùng release) → cache
  `~/.cache/devhubai/native/{version}` → nạp;
- Bundle Central giờ chỉ ~2 MB (parent pom + jar SDK + sources + javadoc).

Pipeline chuẩn: **GitHub Actions build native cho 5 platform → upload GitHub
Release → đóng gói checksum vào jar SDK → ký GPG → upload bundle nhỏ lên Central
Portal → bấm Publish** (workflow `.github/workflows/release.yml`).

## 0. Điều kiện cần kiểm tra TRƯỚC lần publish đầu

1. **Namespace `vn.io.devhub` đã verify trên Central Portal**
   ([central.sonatype.com](https://central.sonatype.com) → Account/Publishing →
   Namespace). Chưa verify thì upload bundle sẽ bị từ chối.
2. **4 GitHub Secrets** trên repo `Devhub-Solutions/DevhubAI`
   (Settings → Secrets and variables → Actions):

   | Secret | Giá trị |
   |---|---|
   | `MAVEN_CENTRAL_USERNAME` | username token Central Portal |
   | `MAVEN_CENTRAL_PASSWORD` | password token Central Portal |
   | `GPG_PRIVATE_KEY` | nội dung file private key CI (ASCII armored) |
   | `GPG_PASSPHRASE` | passphrase của key CI |

   Key CI đã sinh sẵn và public key đã đẩy lên keyserver.ubuntu.com:
   fingerprint `AE3B273439D7C54AD00D54BEF974CAF69D4727A4`, backup nằm ngoài repo
   tại `work/.ci-backups/` (`devhubai-ci-private.asc`, `devhubai-ci-passphrase.txt`)
   — dán hai file đó vào 2 secret trên. **KHÔNG commit key/passphrase vào repo.**
3. **GitHub Actions đã bật** cho repo (mặc định bật với repo public). Workflow
   `release` cần `permissions: contents: write` (đã khai báo trong yml) để tạo
   release + upload asset.

## 1. Chạy pipeline

```bash
# Tạo tag khớp version trong java/pom.xml (hiện là 0.1.2)
git tag v0.1.2 && git push origin v0.1.2
```

Workflow `release` sẽ:

1. Build cdylib Rust **kèm engine mistral.rs** trên 5 runner (Linux x64/arm64,
   macOS Intel/Apple Silicon, Windows x64) — cache Swatinem nên lần sau nhanh;
2. Đổi tên thành asset chuẩn (`devhubai-native-{platform}.{ext}`), sinh
   `SHA256SUMS.txt`, ghi checksum vào resource của jar SDK;
3. Tạo GitHub Release `v{version}` + upload 5 native + `SHA256SUMS.txt`
   (idempotent — chạy lại chỉ upload đè bằng `--clobber`);
4. `mvn -Pcentral -DskipTests deploy`: sources jar + javadoc jar + ký GPG +
   upload **bundle nhỏ (~2 MB)** lên Central Portal;
5. `autoPublish=false` → bundle nằm ở Portal trạng thái *Pending*. Sau khi xem
   qua, bấm **Publish** (hoặc gọi API publish) — vài phút sau artifact xuất
   hiện trên Central.

Có thể thử pipeline không cần tag: tab Actions → `release` → **Run workflow**.

## 2. CI thường nhật

`.github/workflows/ci.yml` chạy trên **mỗi push/PR**:

- `rust`: cargo test + clippy trên 5 OS (reference engine — nhanh);
- `rust-mistralrs`: cargo test với feature mistralrs (Linux, có cache);
- `java`: mvn test với thư viện native thật trên 4 matrix (Linux x64/arm64,
  macOS Apple Silicon, Windows x64; JDK 25) — QRS_LIB_PATH trỏ tới cdylib vừa
  build trên cùng runner.

## 3. Publish thủ công (nếu cần ngoài CI)

```bash
# Đầy đủ điều kiện Central: sources jar + javadoc jar + chữ ký GPG cho mọi artifact
# (cần MAVEN_GPG_PASSPHRASE + key trong keyring và settings.xml server "central")
mvn -Pcentral clean deploy --file java/pom.xml
```

Lưu ý:

- Bundle chỉ hợp lệ khi jar SDK KHÔNG chứa native (0 file .so/.dll/.dylib) —
  native luôn đi qua GitHub Release. Cảnh giác khi ai đó thêm resource native
  vào `java/devhubai/src/main/resources` — sẽ đốt hạn mức Release Size.
- Deploy dùng `--file java/pom.xml`: reactor giờ chỉ có `devhubai`
  (`examples/` ở repo root nằm NGOÀI reactor — không bao giờ bị publish).
- Javadoc đã tắt doclint vì comment tiếng Việt có ký tự Unicode — vẫn build đúng.
- Model GGUF **không bao giờ** nằm trong artifact; người dùng tải qua
  `ModelManager`/`ModelCli` vào cache `~/.cache/devhubai/models` (hoặc ghi đè
  bằng `-Dqwen.model.dir` / `QWEN_MODEL_DIR`).

## 4. Sau khi release

Verify trên [central.sonatype.com](https://central.sonatype.com) bằng tìm
`vn.io.devhub`, sau đó mọi dự án chỉ cần khai báo **MỘT dependency**:

```xml
<dependency>
  <groupId>vn.io.devhub</groupId>
  <artifactId>devhubai</artifactId>
  <version>0.1.2</version>
</dependency>
```

Chạy lần đầu: loader detect OS/arch → tải native đúng platform từ GitHub
Release vào `~/.cache/devhubai/native/0.1.2` → kiểm SHA-256 → nạp. Không cần
chọn OS, không cần dep phụ. Máy không có mạng: tải asset từ trang Releases
về chép vào cache (đúng tên lib) hoặc đặt `QRS_LIB_PATH`.

Native `libqwen_rs_core` build riêng từ `rust-core/` (artifact Java không đóng
gói .so — vá lỗi engine không phải phát hành lại SDK Java; chỉ cần re-run
workflow release).

## 5. Ghi nhận sự kiện 0.1.0 — version bị "đốt" + hạn mức Release Size (2026-12-10)

**Chuyện gì xảy ra:**

1. Trong ngày 2026-12-10, pipeline release (cấu trúc CŨ) đã upload **3 bundle**
   lên Portal (~450 MB/bundle gồm 5 natives jar ~90 MB + jar SDK — lần 1
   `c3a2290a`, lần 2 `a1294f9b`, lần 3 `b7daf0a2`) ⇒ vượt **hạn mức Release Size
   tháng** của org ⇒ **publishing bị chặn đến 01/01/2027**.
2. Bundle cũ `a1294f9b` (cấu trúc 4 module: `devhubai-core`,
   `devhubai-spring-boot-starter`, natives) đã bị bấm **Publish** lên Central
   ⇒ **version 0.1.0 đã bị chiếm bởi cấu trúc cũ** (Central không cho ghi đè
   version đã publish — artifact trên Central là vĩnh viễn).
3. Bundle mới nhất `b7daf0a2` FAILED validation vì mọi component "already
   exists" (0.1.0 đã có) — đã **drop** qua API cho sạch. `c3a2290a` Portal tự
   drop; `a1294f9b` đã PUBLISHED — không thể xóa.

**Giải pháp áp dụng (bản hiện tại):**

- Gom về **1 artifact duy nhất** `vn.io.devhub:devhubai` (xóa 5 module
  `devhubai-natives-*` khỏi reactor);
- Native chuyển lên **GitHub Release + SHA256SUMS.txt** — loader tự tải + kiểm
  checksum (fail closed khi checksum sai);
- Bundle Central từ ~450 MB → **~2 MB** ⇒ hạn mức Release Size về cơ bản không
  còn là vấn đề cho các lần release sau.

**Trạng thái:** `0.1.0` trên Central dùng được nhưng là **cấu trúc cũ**
(`vn.io.devhub:devhubai-core:0.1.0` + natives). Bản **1 dependency**
(`vn.io.devhub:devhubai`) phát hành dưới **0.1.2**.

**Bài học / quy ước:**

- Chạy workflow `release` **mỗi version chỉ MỘT lần** — kiểm tra CI xanh trước
  khi tag (bundle nhỏ nên nếu lỡ chạy lại cũng chỉ tốn ~2 MB hạn mức);
- **KHÔNG bấm Publish** trên Portal nếu chưa đối chiếu deployment là bản mới
  nhất (xem tên version + thời gian upload trong màn hình Deployments);
- Bundle upload lên Portal sẽ chờ ở trạng thái *Validated* — có thể **Drop**
  qua UI/API khi chưa publish; **PUBLISHED thì không xóa được**;
- Native đã PUBLISHED lên GitHub Release **không được thay nội dung** (checksum
  nhúng trong jar + SHA256SUMS sẽ lệch) — vá native thì bump version mới.

**Kế hoạch release 0.1.2:**

```bash
# 1. Đảm bảo CI xanh trên main
# 2. Tag khớp version trong java/pom.xml (0.1.2)
git tag v0.1.2 && git push origin v0.1.2
# 3. Workflow release: build 5 native → GitHub Release v0.1.2 + SHA256SUMS
# 4. Deploy bundle ~2 MB lên Central Portal
# 5. Bấm Publish trên https://central.sonatype.com/publishing/deployments
#    (hoặc POST /api/v1/publisher/publish?name=Deployment — auth Basic token)
```

## 6. Bài học glibc — native linux PHẢI pin runner cũ (0.1.1 → 0.1.2)

E2E người dùng cuối sau khi 0.1.1 PUBLISHED phát hiện: native
`devhubai-native-linux-x86_64.so` build trên `ubuntu-latest` = **Ubuntu 26.04
(glibc 2.43)** — `dlopen` thất bại trên Debian 13 (glibc 2.41), Ubuntu 24.04
(2.39), Debian 12 (2.36)… với lỗi `GLIBC_2.43 not found`.

Quy ước bắt buộc:

- Native linux (x86_64 + aarch64) build trên **ubuntu-22.04 / ubuntu-22.04-arm**
  (glibc 2.35) — chạy được từ Debian 12 / Ubuntu 22.04 trở lên;
- Cache key Swatinem phải có `${{ matrix.os }}` — tránh tái dùng artifact build
  trên runner glibc khác;
- macOS/Windows không bị (SDK Apple cho target cũ, MSVC tự chứa runtime).
