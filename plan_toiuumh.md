# Kế hoạch phát triển – Tối ưu màn hình bằng `SessionCache` (Ý tưởng 1)

**Dự án:** Financier (https://github.com/dawn2819/Financier, commit gốc `b4a9585`)
**Ý tưởng được chọn:** Ý tưởng 1 – Bộ nhớ đệm phiên trong RAM và cache kho mã hóa. Điểm hiệu suất dự đoán **≈ 36**, cao nhất trong `report_ytuongtoiuu.md`.
**Nhân sự:** 3 người, mỗi người có một agent hỗ trợ
**Thời lượng:** 7 ngày làm việc, chia thành 6 phiên (S0–S5)
**Nhánh:** `perf/session-cache` (tách từ `main`)

---

## 1. Mục tiêu và tiêu chí nghiệm thu

| Chỉ số (đo ở S0 và S4) | Baseline ước lượng | Mục tiêu bắt buộc | Mục tiêu kỳ vọng |
|---|---|---|---|
| B3 – main thread mỗi lần chạm (p95) | 15–45 ms | **< 2 ms** | < 0,3 ms |
| B4 – khung rớt mỗi lần chạm (120 Hz) | 2–5 | **≤ 0,2 trung bình** | 0 |
| B5 – số lần `openEncryptedPrefs` trên main (khởi động → Dashboard) | 15–20 | **≤ 2** | 1 |
| B11 – janky frames (hành trình chuẩn) | 10–20 % | **giảm ≥ 40 %** | giảm 55 % |
| B1 – khởi động lạnh | 1,0–1,6 s | không tệ hơn | −12 % |
| Test bảo mật P1–P5 hiện có | xanh | **100 % xanh** | – |
| Hành vi khoá phiên (3 phút không hoạt động, nền > 3 phút, khởi động lại máy) | đúng | **giữ nguyên**, không khoá muộn hơn | – |

**Ràng buộc bảo mật không được vi phạm:**
1. Không fallback sang SharedPreferences thường. Keystore lỗi thì coi như **phiên bị khoá** (fail-closed).
2. `lockSession`, `clearSession`, `unlockSession`, `saveSession` vẫn ghi xuống đĩa **đồng bộ** (`commit()`) trước khi trả về.
3. Nếu tiến trình bị kill, mốc hoạt động lưu trên đĩa chỉ được **cũ hơn** thực tế (khoá sớm hơn), không bao giờ mới hơn.
4. Không giữ mật khẩu hay token trong RAM lâu hơn hiện nay. Snapshot chỉ lưu `hasToken: Boolean`, token vẫn đọc từ kho khi thật sự cần.

---

## 2. Thiết kế kỹ thuật tóm tắt

```
                ┌───────────────────────────────┐
 UI / Widget ──►│ SessionManager (API giữ nguyên)│
                │  reads  → SessionSnapshot (RAM, AtomicReference)
                │  writes → SecurePrefsStore ──► EncryptedSharedPreferences (1 instance/kho)
                └──────────────┬────────────────┘
                               │ flush hoạt động (≤ 15 s, onPause/onStop) – luồng nền
                         ActivityFlusher (single-thread executor)
```

| Thành phần | File | Thay đổi |
|---|---|---|
| `SecurePrefsStore` | `common/AuthVault.kt` | `openEncryptedPrefs` cache theo `prefName` (`ConcurrentHashMap` + double-checked). `MasterKey` dựng một lần. Có `invalidate()` khi gặp `SecureStorageException`. Giữ nguyên hook `testPrefsProvider`. |
| `BootCountCache` | `common/AuthVault.kt` | `readBootCount` đọc một lần cho mỗi tiến trình (`@Volatile` lazy). Test vẫn truyền `bootCount` qua tham số như hiện nay. |
| `SessionSnapshot` | `common/SessionSnapshot.kt` (mới) | `data class` bất biến: userId, username, displayName, role, avatarColor, avatarPath, isLoggedIn, isLocked, hasToken, lastActivityElapsed, lastBoot, bgElapsed, bgBoot. |
| `SessionManager` | `common/SessionManager.kt` | Nạp snapshot lười từ kho ở lần truy cập đầu tiên. Mọi `get*/is*/requiresReauthentication` đọc từ RAM. Ghi theo kiểu write-through + `commit()` trong `synchronized(lock)`. `recordUserActivity` chỉ cập nhật RAM rồi xếp lịch flush. Thêm `flushActivity()` và `resetForTest()`. |
| `MainActivity` | `MainActivity.kt` | `onUserInteraction` không còn I/O. `onPause` gọi `SessionManager.flushActivity()` (nền). `onResume` bỏ các lời gọi kiểm tra lặp. |
| Lifecycle | `FinancierApp` (Application mới) hoặc `ProcessLifecycleOwner` | Flush khi app xuống nền (`ON_STOP` của tiến trình). |

**Sơ đồ đọc ở đường nóng sau tối ưu:**
`onUserInteraction` → `snapshot.copy(lastActivity = now)` (CAS) → `handler.postDelayed`. Không đụng Keystore, không giải mã, không đọc đĩa.

---

## 3. Phân vai

| Vai | Người | Agent hỗ trợ | Phạm vi file (không chồng lấn) |
|---|---|---|---|
| **R1 – Core Security Dev** (trưởng nhóm kỹ thuật) | Người 1 | **Agent A – "core-session"** | `common/AuthVault.kt`, `common/SessionManager.kt`, `common/SessionSnapshot.kt` (mới) |
| **R2 – UI Integration Dev** | Người 2 | **Agent B – "callsite-migrator"** | `MainActivity.kt`, `ui/**` (26 file gọi `SessionManager`), `widget/FinanceWidgetProvider.kt`, `FinancierApp.kt` (mới), `AndroidManifest.xml` |
| **R3 – QA Performance & Security** | Người 3 | **Agent C – "perf-sec-verifier"** | `app/src/test/**` (test mới), module `:macrobenchmark` (mới), `docs/perf/**` |

Quy tắc phối hợp:
- Mỗi người chỉ sửa file thuộc phạm vi của mình. Thay đổi ngoài phạm vi phải qua PR có người sở hữu review.
- Agent chỉ làm trong worktree riêng của người phụ trách và **không push hay merge**. Người phụ trách review diff của agent trước khi commit.
- Họp nhanh 15 phút đầu mỗi phiên. Hợp đồng API (S1) được đóng băng trước S2.

---

## 4. Các phiên làm việc

### S0 – Đo baseline thật (Ngày 1, sáng) · Chủ trì: R3

| Ai | Nhiệm vụ | Đầu ra |
|---|---|---|
| **R3 + Agent C** | Tạo module `:macrobenchmark` với 3 hành trình: (1) khởi động lạnh → Login, (2) đăng nhập → Dashboard có dữ liệu, (3) chạm 20 lần và cuộn danh sách Giao dịch. Thu `StartupTimingMetric`, `FrameTimingMetric` và trace Perfetto. Seed dữ liệu 2.000 và 10.000 giao dịch. | `docs/perf/baseline.md` có số đo thật cho B1, B3, B4, B5, B11 |
| **R3** | Thêm `Trace.beginSection("openEncryptedPrefs")` (chỉ bản debug/benchmark) để đếm B5 | Số lần mở kho trên main |
| **R1, R2** | Đọc báo cáo, chạy lại trace trên máy cá nhân (1 máy tầm trung, 1 máy yếu nếu có) | Xác nhận hoặc điều chỉnh ước lượng |

**Cổng kiểm tra:** nếu B3 đo được < 5 ms, nhóm họp lại để cân nhắc chuyển sang Ý tưởng 2.

### S1 – Thiết kế và hợp đồng API (Ngày 1 chiều – Ngày 2 sáng) · Chủ trì: R1

| Ai | Nhiệm vụ | Đầu ra |
|---|---|---|
| **R1 + Agent A** | Viết `docs/perf/session-cache-design.md`: cấu trúc `SessionSnapshot`, chiến lược khoá (`synchronized` cho ghi, `AtomicReference` cho đọc), quy tắc flush 15 s, cách invalidate cache khi Keystore lỗi, bảng ánh xạ từng hàm cũ sang hành vi mới | Tài liệu thiết kế + chữ ký API đóng băng |
| **R2 + Agent B** | Kiểm kê **138 lời gọi** `SessionManager.get*/is*` trong 26 file. Phân loại: (a) chỉ đọc, giữ API; (b) gọi trên main ở `onResume`/`onViewCreated`; (c) gọi từ receiver/widget. Tìm lời gọi lặp có thể bỏ. | `docs/perf/callsite-inventory.md` |
| **R3 + Agent C** | Viết test plan bảo mật: timeout 3 phút, nền > 3 phút, đổi bootCount, khoá thủ công, Keystore ném lỗi, race đọc/ghi đa luồng, process death (snapshot mất, đĩa cũ hơn), widget thấy trạng thái khoá | `docs/perf/test-plan.md` |

**Cổng kiểm tra:** R1, R2, R3 cùng duyệt tài liệu thiết kế. Từ đây API được đóng băng.

### S2 – Triển khai lõi (Ngày 2 chiều – Ngày 4) · Song song

| Ai | Nhiệm vụ | Đầu ra / DoD |
|---|---|---|
| **R1 + Agent A** | 1. Cache `openEncryptedPrefs` và `MasterKey`, kèm `invalidate()` khi lỗi. 2. `BootCountCache`. 3. Tạo `SessionSnapshot` và nạp lười. 4. Viết lại `SessionManager`: đọc từ RAM, ghi write-through + `commit()`. 5. `recordUserActivity` chỉ cập nhật RAM, `flushActivity()` chạy trên executor đơn luồng, giới hạn ≤ 1 lần mỗi 15 s. 6. `resetForTest()` để tương thích bộ test P1–P5. | PR "core": build xanh, **P1–P5 xanh**, không đổi chữ ký public |
| **R3 + Agent C** | Viết test mới (Robolectric) theo test plan: `SessionCacheSecurityTest` (≥ 12 case), `SessionCacheConcurrencyTest` (100 luồng đọc/ghi, không có trạng thái "mở khoá" sai), `ActivityFlushTest` (đĩa không bao giờ mới hơn RAM; process death → khoá sớm hơn hoặc đúng hạn). Đặt `@Ignore` cho tới khi PR core sẵn sàng. | Bộ test sẵn sàng chạy |
| **R2 + Agent B** | Chuẩn bị nhánh tích hợp: tạo `FinancierApp` và đăng ký trong Manifest, observer `ProcessLifecycleOwner` để flush khi xuống nền. Viết sẵn patch cho `MainActivity` (chưa merge). | Patch chờ PR core |

### S3 – Tích hợp vào màn hình (Ngày 4 chiều – Ngày 5) · Chủ trì: R2

| Ai | Nhiệm vụ | Đầu ra / DoD |
|---|---|---|
| **R2 + Agent B** | 1. `MainActivity.onUserInteraction` chỉ còn `recordUserActivity` (RAM) + đặt lại timer. 2. `onResume` gộp các kiểm tra phiên thành một lời gọi. 3. `onPause` gọi `flushActivity()`. 4. Rà các lời gọi loại (b) trong 26 file UI và bỏ lời gọi lặp (ví dụ `getUserId()` gọi nhiều lần trong cùng fragment). 5. Kiểm tra `FinanceWidgetProvider` và `SmsReceiver` vẫn đọc đúng trạng thái khoá. | PR "integration": build xanh, chạy thủ công 5 hành trình chính không lỗi |
| **R1** | Review PR integration, xử lý góp ý về lõi | Approve |
| **R3 + Agent C** | Gỡ `@Ignore`, chạy toàn bộ test trên PR core + integration, báo lỗi | Báo cáo test |

### S4 – Kiểm thử bảo mật và đo hiệu suất (Ngày 6) · Chủ trì: R3

| Ai | Nhiệm vụ | Đầu ra / DoD |
|---|---|---|
| **R3 + Agent C** | Chạy lại Macrobenchmark của S0 trên cùng thiết bị, cùng dữ liệu, 10 lần lặp. So sánh B1, B3, B4, B5, B11. Lấy trace Perfetto đường `onUserInteraction` trước và sau. | `docs/perf/result.md`: bảng trước/sau và đánh giá đạt/không đạt tiêu chí mục 1 |
| **R3** | Kiểm thử thủ công bảo mật: để máy yên 3 phút, đưa app xuống nền 3 phút, khởi động lại máy, kill tiến trình bằng `adb shell am kill`, xoá khoá Keystore (máy root/emulator) | Checklist ký tên |
| **R1** | Review bảo mật độc lập phần diff lõi (có thể dùng `/security-review`) | Biên bản review |
| **R2** | Kiểm thử cảm quan theo kịch bản người dùng trong `report_hsmhtruoc.md` §4, chấm lại bảng điểm | Bảng điểm cảm quan sau tối ưu |

**Cổng kiểm tra:** tất cả tiêu chí "bắt buộc" ở mục 1 đạt. Nếu không đạt, quay lại S2/S3 với lỗi cụ thể.

### S5 – Hoàn thiện và phát hành (Ngày 7) · Chủ trì: R1

| Ai | Nhiệm vụ | Đầu ra |
|---|---|---|
| **R1** | Gộp PR vào `main` sau khi đủ 2 approve. Cập nhật `README`/`ROADMAP`. Gắn tag phiên bản. | Release candidate |
| **R2** | Thử bản release (minify/R8): kiểm tra ProGuard không làm hỏng Tink hay EncryptedSharedPreferences | Bản release chạy ổn |
| **R3** | Đưa benchmark B3/B11 vào CI (chạy theo lịch hoặc thủ công) để chặn hồi quy | Job CI benchmark |

---

## 5. Lịch tổng quan

| Ngày | R1 (Core) | R2 (UI) | R3 (QA/Perf) |
|---|---|---|---|
| 1 | S0 đọc trace → S1 thiết kế | S0 trace → S1 kiểm kê call-site | **S0 baseline** → S1 test plan |
| 2 | S1 chốt API → **S2 lõi** | S2 chuẩn bị Application/lifecycle | S2 viết test |
| 3 | **S2 lõi** | S2 patch MainActivity | S2 viết test |
| 4 | S2 hoàn tất PR core → review S3 | **S3 tích hợp** | S3 chạy test |
| 5 | Review / sửa | **S3 tích hợp** | S3 chạy test |
| 6 | Review bảo mật | Kiểm thử cảm quan | **S4 đo và kiểm thử** |
| 7 | **S5 phát hành** | Kiểm tra bản release | CI benchmark |

---

## 6. Brief giao việc cho agent

**Agent A – core-session** (làm việc dưới R1):
> Trong `app/src/main/java/com/financier/app/common/`, cache instance của `AuthVault.openEncryptedPrefs` theo tên kho (thread-safe, có invalidate khi gặp `SecureStorageException`, giữ hook `testPrefsProvider`). Cache `readBootCount` theo tiến trình. Tạo `SessionSnapshot` và viết lại phần đọc của `SessionManager` để lấy từ RAM. Mọi lệnh ghi khoá/mở/xoá phiên vẫn `commit()` đồng bộ và cập nhật snapshot trong cùng một khối đồng bộ. `recordUserActivity` chỉ cập nhật RAM, flush ≤ 15 s/lần trên executor nền, đảm bảo giá trị trên đĩa không bao giờ mới hơn RAM. Không đổi chữ ký public. Hoàn thành khi `./gradlew testDebugUnitTest` xanh toàn bộ, gồm P1–P5. Không push.

**Agent B – callsite-migrator** (làm việc dưới R2):
> Kiểm kê mọi lời gọi `SessionManager.*` trong `ui/`, `MainActivity.kt`, `widget/`, `receiver/` và xuất bảng phân loại. Sau khi PR core được merge vào nhánh: bỏ I/O khỏi `MainActivity.onUserInteraction`, gộp kiểm tra phiên ở `onResume`, thêm flush ở `onPause` và `ProcessLifecycleOwner` `ON_STOP`, bỏ lời gọi lặp trong fragment. Không sửa file trong `common/`. Hoàn thành khi build xanh và 5 hành trình chính chạy được trên emulator. Không push.

**Agent C – perf-sec-verifier** (làm việc dưới R3):
> Tạo module `:macrobenchmark` đo khởi động lạnh, đăng nhập → Dashboard, 20 lần chạm và cuộn danh sách Giao dịch với 2.000 và 10.000 giao dịch seed. Viết `SessionCacheSecurityTest`, `SessionCacheConcurrencyTest`, `ActivityFlushTest` theo `docs/perf/test-plan.md`. Xuất `docs/perf/baseline.md` (S0) và `docs/perf/result.md` (S4) với bảng trước/sau cho B1, B3, B4, B5, B11. Chỉ báo số đo thật, ghi rõ thiết bị và số lần lặp. Không push.

---

## 7. Rủi ro và phương án xử lý

| Rủi ro | Khả năng | Ảnh hưởng | Phương án |
|---|---|---|---|
| Snapshot lệch với đĩa → mở khoá sai | Thấp | **Rất cao** | Ghi khoá/mở theo kiểu write-through + `commit()` trong cùng lock. Có test đồng thời. Ở S4, review bảo mật độc lập. |
| Keystore bị vô hiệu (đổi khoá màn hình) khi instance kho đang được cache | Thấp | Cao | Bắt `SecureStorageException` / `GeneralSecurityException` → `invalidate()` → coi phiên là khoá. Có test giả lập. |
| Process death làm mất hoạt động chưa flush | Trung bình | Thấp | Theo thiết kế, app chỉ khoá **sớm hơn** tối đa 15 s. Ghi chú trong tài liệu. |
| Bộ test P1–P5 phụ thuộc hành vi đọc trực tiếp từ kho | Trung bình | Trung bình | Thêm `resetForTest()` và gọi trong `@Before`. R3 rà test ngay ở S2. |
| Lợi ích thực đo thấp hơn ước lượng | Trung bình | Trung bình | Cổng kiểm tra ở S0. Nếu B3 < 5 ms, cân nhắc chuyển sang Ý tưởng 2 hoặc 5. |
| R8 loại bỏ class Tink cần thiết | Thấp | Cao | S5 thử bản release và bổ sung keep rule nếu cần. |

---

## 8. Kết quả kỳ vọng sau khi hoàn thành

Áp dụng **riêng** Ý tưởng 1 lên baseline:
- Mỗi lần chạm chiếm main thread **15–45 ms → < 0,3 ms**. Không còn khựng khi bấm hoặc bắt đầu cuộn.
- Janky frames **10–20 % → 4–9 %**.
- Số lần mở kho mã hóa trên main khi khởi động: **15–20 → 1**.
- Khởi động lạnh giảm thêm **khoảng 12 %**. Đăng nhập → Dashboard giảm **khoảng 8 %**.
- Điểm cảm quan "Độ nhạy khi chạm / cuộn" dự kiến tăng **từ 5 lên 8–9/10**.
