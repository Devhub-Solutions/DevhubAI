# Publish devhubai lên Maven Central — qua GitHub Actions

Tọa độ đã chốt của thư viện (chung mẫu FlowSQL — **người dùng chỉ thêm 1 dep**):

| Artifact | GAV |
|---|---|
| Parent (POM) | `vn.io.devhub:devhubai-parent:0.1.1` |
| **SDK — dep duy nhất cho người dùng** | `vn.io.devhub:devhubai:0.1.1` |
| Natives nội bộ (5 platform, jar chỉ chứa native) | `vn.io.devhub:devhubai-natives-{linux,macos,windows}-{x86_64,aarch64}:0.1.1` |

- `devhubai` = FFM binding + SPI + memory gate + model manager + **Spring Boot
  3 auto-config nhúng trong cùng jar** (optional — người dùng thuần Java không
  kéo theo Spring).
- Natives là artifact nội bộ: `NativeLibLoader` tự tải jar đúng platform từ
  Central lần đầu chạy (mặc định) — hoặc người dùng thêm dep natives scope
  `runtime` khi muốn offline.

Pipeline chuẩn: **GitHub Actions build native cho 5 platform → đóng gói natives
jar → ký GPG → upload bundle lên Central Portal → bấm Publish** (workflow
`.github/workflows/release.yml`). Người dùng tải về là chạy được ngay nhờ
`NativeLibLoader` (bundled trong classpath hoặc tự tải natives jar lần đầu chạy).

## 0. Điều kiện cần kiểm tra TRƯỚC lần publish đầu

1. **Namespace `vn.io.devhub` đã verify trên Central Portal**
   ([central.sonatype.com](https://central.sonatype.com) → Account/Publishing →
   Namespace → verify bằng DNS TXT record của `devhub.io.vn`). Chưa verify thì
   upload bundle sẽ bị từ chối.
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
3. **GitHub Actions đã bật** cho repo (mặc định bật với repo public).

## 1. Chạy pipeline

```bash
# Tạo tag khớp version trong java/pom.xml (hiện là 0.1.1)
git tag v0.1.1 && git push origin v0.1.1
```

Workflow `release` sẽ:

1. Build cdylib Rust **kèm engine mistral.rs** trên 5 runner (Linux x64/arm64,
   macOS Intel/Apple Silicon, Windows x64) — cache Swatinem nên lần sau nhanh;
2. Đặt từng native vào đúng module `devhubai-natives-<platform>/native/`;
3. `mvn -Pcentral -DskipTests deploy`: sources jar + javadoc jar + ký GPG mọi
   artifact + upload **một bundle duy nhất** lên Central Portal;
4. `autoPublish=false` → bundle nằm ở Portal trạng thái *Pending*. Sau khi xem
   qua, bấm **Publish** (hoặc gọi API publish) — vài phút sau artifact xuất
   hiện trên Central.

Có thể thử pipeline không cần tag: tab Actions → `release` → **Run workflow**.

## 2. CI thường nhật

`.github/workflows/ci.yml` chạy trên **mỗi push/PR**:

- `rust`: cargo test + clippy trên 5 OS (reference engine — nhanh);
- `rust-mistralrs`: cargo test với feature mistralrs (Linux, có cache);
- `java`: mvn test với thư viện native thật trên 6 matrix (Linux x64/arm64,
  macOS Intel/ARM, Windows x64; JDK 25 + JDK 22 trên Linux x64).

## 3. Publish thủ công (nếu cần ngoài CI)

```bash
# Đầy đủ điều kiện Central: sources jar + javadoc jar + chữ ký GPG cho mọi artifact
# (cần MAVEN_GPG_PASSPHRASE + key trong keyring và settings.xml server "central")
mvn -Pcentral clean deploy --file java/pom.xml
```

Lưu ý:

- Natives jar phải có sẵn lib trong `java/devhubai-natives/*/native/` trước khi
  deploy (CI tự đặt; trên máy dev jar chỉ chứa README+LICENSE — không publish).
- Deploy dùng `--file java/pom.xml`: reactor gồm `devhubai` + 5 natives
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
  <version>0.1.1</version>
</dependency>
```

Chạy lần đầu: loader tự tải native đúng platform từ Central vào
`~/.cache/devhubai/native/0.1.1` rồi nạp — không cần chọn OS, không cần dep phụ.
Máy không có mạng: thêm `devhubai-natives-{platform}` scope `runtime`.

Native `libqwen_rs_core` build riêng từ `rust-core/` (artifact Java không đóng
gói .so — vá lỗi engine không phải phát hành lại SDK Java).

## 5. Ghi nhận sự kiện 0.1.0 — version bị "đốt" + hạn mức Release Size (2026-12-10)

**Chuyện gì xảy ra:**

1. Trong ngày 2026-12-10, pipeline release đã upload **3 bundle** lên Portal
   (~450 MB/bundle gồm 5 native ~90 MB + jar SDK — lần 1 `c3a2290a`, lần 2
   `a1294f9b`, lần 3 `b7daf0a2`) ⇒ vượt **hạn mức Release Size tháng** của org
   `Devhub Solutions` ⇒ **publishing bị chặn đến 01/01/2027**.
2. Bundle cũ `a1294f9b` (cấu trúc 4 module: `devhubai-core`,
   `devhubai-spring-boot-starter`, natives) đã bị bấm **Publish** lên Central
   ⇒ **version 0.1.0 đã bị chiếm bởi cấu trúc cũ** (Central không cho ghi đè
   version đã publish — artifact trên Central là vĩnh viễn).
3. Bundle mới nhất `b7daf0a2` (cấu trúc 1-dep) FAILED validation vì mọi
   component "already exists" (0.1.0 đã có) — đã **drop** qua API cho sạch.
   `c3a2290a` Portal tự drop; `a1294f9b` đã PUBLISHED — không thể xóa.

**Trạng thái hiện tại:** `0.1.0` trên Central dùng được nhưng là **cấu trúc
cũ** (`vn.io.devhub:devhubai-core:0.1.0` + `devhubai-natives-*`). Bản **1
dependency** (`vn.io.devhub:devhubai`) phát hành dưới **0.1.1**.

**Bài học / quy ước:**

- Chạy workflow `release` **mỗi version chỉ MỘT lần** (mỗi lần tốn ~450 MB
  hạn mức tháng) — kiểm tra CI xanh trước khi tag.
- **KHÔNG bấm Publish** trên Portal nếu chưa đối chiếu deployment là bản mới
  nhất (xem tên version + thời gian upload trong màn hình Deployments).
- Bundle upload lên Portal sẽ chờ ở trạng thái *Validated* — có thể **Drop**
  qua UI/API khi chưa publish; **PUBLISHED thì không xóa được**.

**Kế hoạch release 0.1.1** (sau 01/01/2027 khi hạn mức reset, hoặc liên hệ
Sonatype support nâng hạn mức):

```bash
# 1. Đảm bảo CI xanh trên main
# 2. Tag khớp version trong java/pom.xml (0.1.1)
git tag v0.1.1 && git push origin v0.1.1
# 3. Workflow release build 5 native + upload bundle (~450 MB quota)
# 4. Bấm Publish trên https://central.sonatype.com/publishing/deployments
```
