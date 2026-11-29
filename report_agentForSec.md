# Phản hồi & Thẩm định kỹ thuật cho 4 tài liệu bảo mật Financier

**Ngày thẩm định:** 29/11/2026 · **Phạm vi đối chiếu:** Mã nguồn thực tế trên nhánh `main` (commit `d85017d` + thay đổi đang staged ở `gradle/wrapper/gradle-wrapper.properties`) đối chiếu với 4 tài liệu: [report_sec.md](report_sec.md), [report_y_tuong.md](report_y_tuong.md), [plan_s3c.md](plan_s3c.md), [logic_s3c.md](logic_s3c.md).

**Kết luận nhanh:** Phần lớn chẩn đoán trong [report_sec.md](report_sec.md) chính xác với mã nguồn, nhưng **chưa thể triển khai nguyên trạng** [plan_s3c.md](plan_s3c.md) và [logic_s3c.md](logic_s3c.md) vì có:
1. **1 lỗi chặn build ngay từ đầu** chưa được 4 tài liệu đề cập.
2. **3 hạng mục bất khả thi / vượt ngoài phạm vi** của một ứng dụng Android local-first không có backend.
3. **6 điểm chưa hợp lý hoặc mâu thuẫn nội bộ** dễ gây gãy chức năng hoặc tăng rủi ro hồi quy không cần thiết.
4. **Một số lỗ hổng và lỗi logic thực tế** trong mã nguồn chưa được 4 tài liệu phát hiện.

---

## 1. Lỗi chặn build hiện hữu (Chưa có trong 4 tài liệu)

- **Gradle Wrapper `9.7.1` không tương thích với AGP `8.13.2`:**
  - Tập tin `gradle/wrapper/gradle-wrapper.properties:4` hiện đang có thay đổi staged trỏ tới `gradle-9.7.1-bin.zip` (thay vì `gradle-8.13-bin.zip`), trong khi `build.gradle:13` dùng `com.android.application` `8.13.2` và `org.jetbrains.kotlin.android` `1.9.22`.
  - Khi chạy `.\gradlew.bat testDebugUnitTest --offline` (với `JAVA_HOME=C:\Program Files\Android\openjdk\jdk-21.0.8`), build thất bại ngay ở `app/build.gradle:2` với lỗi: `Plugin 'com.android.internal.application' relies on 'org.gradle.api.problems.internal.InternalProblems', a Gradle internal API that was removed in Gradle 9.6.0.`
  - `ROADMAP.md` trước đó chỉ ghi nhận thiếu `JAVA_HOME`, chưa phát hiện xung đột Gradle 9.7.1 này.
- **Cấu hình `gradle/libs.versions.toml` lệch với dự án thực tế:**
  - `gradle/libs.versions.toml` khai báo `kotlin = "2.2.10"` và `composeBom`, nhưng `app/build.gradle` không dùng Version Catalog (`libs.*`) và không dùng Jetpack Compose (`ui/theme/Theme.kt:1-3` ghi rõ dự án dùng XML View-based). Cần dọn hoặc đồng bộ để tránh nhầm lẫn khi bổ sung thư viện ở P1–P4.

---

## 2. Các điểm bất khả thi đối với dự án hiện tại

### 2.1. Dựng "Cổng AI Cloud", quản lý khóa dịch vụ, quota backend & SPKI Pinning (`plan_s3c.md` P4, `logic_s3c.md` §5, `report_y_tuong.md` S06/S08)
- **Vì sao bất khả thi trong repo này:**
  - Financier hiện tại là **100% ứng dụng Android local-first**, không có mã nguồn backend, không có tên miền, không có hệ thống đăng ký tài khoản/thiết bị trên máy chủ, không có dịch vụ cấp token phiên ngắn hạn, và hiện hoạt động theo mô hình **BYOK** (người dùng tự dán Gemini API key tại `AiChatFragment.kt:104-170`, hoặc dùng engine On-Device trong `AiRepository.kt:186-386`).
  - Yêu cầu *"Cổng AI xác thực client bằng phiên dịch vụ ngắn hạn... Khóa nhà cung cấp chỉ dùng ở lượt gọi từ cổng đến Gemini... Cổng dùng bộ đếm nguyên tử theo định danh dịch vụ... App pin SHA-256 của SPKI cho tên miền cổng do dự án quản lý, gồm pin hiện hành và pin dự phòng"* đòi hỏi một **dự án backend + hạ tầng tên miền/TLS/CI riêng biệt**, không thể thực hiện chỉ bằng mã Android trong workspace này.
  - Không thể thay thế bằng cách **SPKI-pin thẳng tới `generativelanguage.googleapis.com`** trong APK phát hành trực tiếp, vì Google xoay vòng chứng thư/CA động và pin cứng dễ làm tính năng Cloud AI hỏng hàng loạt.
- **Hướng khả thi thay thế:**
  - Giữ mô hình **BYOK + On-Device** trong repo Android này (hoặc tách phần Backend AI Gateway thành dự án riêng ngoài phạm vi repo).
  - Trên client Android: chuyển Gemini API key từ query URL (`GeminiApiService.kt:12`) sang header `x-goog-api-key`, tách công tắc Local/Cloud độc lập với việc có key hay không, chặn `BuildConfig.GEMINI_API_KEY` ở bản release, lọc PII đầu vào/đầu ra, và áp dụng rate-limit/khóa đồng thời ở mức client (single-flight + cooldown).

### 2.2. Kết hợp "Tín hiệu toàn vẹn thiết bị" (Play Integrity) trong S13 (`logic_s3c.md` §7, `report_y_tuong.md` S13)
- **Vì sao bất khả thi ở cấu hình hiện tại:**
  - `app/build.gradle` không có phụ thuộc Google Play Integrity API, ứng dụng đang phân phối APK trực tiếp (`serve_apk.js` / `.apk-download/`) chứ chưa gắn dự án Google Play Console, và **không có backend server** để giải mã/xác minh verdict của Play Integrity (xác minh token Play Integrity ngay trên thiết bị không an toàn).
- **Hướng khả thi thay thế:**
  - Chỉ dùng kiểm tra cục bộ gọn nhẹ: API hệ thống cho Developer Options (`Settings.Global.DEVELOPMENT_SETTINGS_ENABLED` / `ADB_ENABLED`) và heuristic root mức tối thiểu mang tính **cảnh báo/tư vấn** (advisory), không khóa người dùng hợp lệ.

### 2.3. Argon2id hoặc PBKDF2-HMAC-SHA-256 `600.000 vòng` cho PIN 6 chữ số (`logic_s3c.md` §2, `report_y_tuong.md` S01)
- **Vấn đề khả thi & hiệu năng:**
  - `app/build.gradle` hiện không có thư viện Argon2id nào. Bổ sung Argon2id phải kéo thư viện native JNI (`.so` cho từng ABI), tăng dung lượng APK và rủi ro tương thích R8/NDK cho một ứng dụng nhỏ.
  - Android API 30+ đã tích hợp sẵn `SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")`, không cần phụ thuộc ngoài. Tuy nhiên **600.000 vòng** (mốc OWASP cho mật khẩu server-side) chạy trên điện thoại API 30 tầm trung có thể gây khựng UI 0.5–2 giây mỗi lần mở khóa. Hơn nữa, về mặt mật mã học, PIN 6 chữ số chỉ có $10^6$ tổ hợp — nếu kẻ tấn công có được bản hash offline thì KDF 600k vòng vẫn vét cạn được trong thời gian ngắn.
- **Hướng hợp lý hơn:**
  - Dùng **PBKDF2-HMAC-SHA-256** với số vòng đo hiệu năng thực tế (~100.000–210.000 vòng tùy độ trễ < 250ms trên thiết bị thử nghiệm) **kết hợp bắt buộc** lưu verifier/salt trong kho được **Android Keystore** bảo vệ (`SEC-02`) và bộ đếm khóa tạm bền vững (`S09`).

---

## 3. Các điểm chưa hợp lý hoặc mâu thuẫn giữa 4 tài liệu và mã nguồn

### 3.1. S04 — Mã hóa AES-256-GCM cấp trường cho `amount` và `note` bên trong SQLCipher (`report_y_tuong.md` S04, `plan_s3c.md` P2, `logic_s3c.md` §3)
- **Vì sao chưa hợp lý:**
  - **Không tăng ranh giới bảo mật thực tế:** Một khi hoàn thành `SEC-02` (SQLCipher dùng khóa 256-bit ngẫu nhiên mỗi bản cài, bọc bởi Android Keystore), toàn bộ file DB trên đĩa đã được mã hóa AES-256-CBC + HMAC-SHA512 ở tầng trang SQLite. Khi người dùng mở app và mở khóa DB, cả khóa SQLCipher lẫn khóa AES-GCM cấp trường đều phải nằm trong bộ nhớ tiến trình ứng dụng, nên AES-GCM cấp trường không chặn thêm được kẻ tấn công đã kiểm soát tiến trình runtime, cũng không cách ly được khóa giữa 2 profile nếu dùng chung 1 khóa Keystore của app.
  - **Phá vỡ toàn bộ truy vấn SQL & hiệu năng:** `TransactionDao.kt` đang dùng `SUM(amount)` (các dòng 51, 61, 72, 81, 104, 113, 121, 129, 138), `GROUP BY category`, và `note LIKE '%' || :query || '%'` (dòng 91). Nếu biến `amount` và `note` thành ciphertext AES-GCM:
    - Tìm kiếm theo `note` (`TransactionsViewModel.kt:53`) không thể lọc bằng SQL và không thể phân trang đúng nếu chưa giải mã toàn bộ lịch sử.
    - `DashboardViewModel`, `BudgetViewModel`, `ReportsViewModel`, `AiChatViewModel` và `FinanceWidgetProvider` (chạy trong `BroadcastReceiver.goAsync()` có giới hạn thời gian) sẽ phải đọc và giải mã từng dòng bằng `Cipher` trong bộ nhớ.
  - **Khối lượng P2 bị phình to không cần thiết:** Vừa đổi khóa SQLCipher, vừa di trú schema v5, vừa xóa `card_pin`, vừa đổi `Double` sang số nguyên, vừa bỏ toàn bộ SQL `SUM`/`LIKE` để viết lại tầng DAO + báo cáo + widget là nguồn gây lỗi lớn nhất của cả kế hoạch.
- **Khuyến nghị:** Loại bỏ hoặc hoãn vô thời hạn **S04 (mã hóa cấp trường `amount`/`note`)**; tập trung làm triệt để **S03/SEC-02** (SQLCipher + khóa ngẫu nhiên bọc bởi Android Keystore) + tách dữ liệu theo `userId` (hoặc DB riêng theo hồ sơ nếu muốn cô lập sâu).

### 3.2. Gỡ seed `@dawn` ở P0 nhưng chưa xử lý logic nghiệp vụ phụ thuộc `"dawn"` (`SEC-04`, `plan_s3c.md` P0)
- **Mâu thuẫn trong mã nguồn hiện tại:**
  - `SessionManager.kt:125-128`: `isDawnAdmin()` kiểm tra `username == "dawn"`, **không kiểm tra `role == "admin"`**.
  - `RegisterDialog.kt:50-78`: Cho phép người dùng mới đăng ký bất kỳ username nào (không chặn `"dawn"`!). Nếu P0 chỉ bỏ seed `@dawn` trong `AppDatabase.kt` mà không sửa `isDawnAdmin()` và `RegisterDialog`, bất kỳ ai trên bản Release cũng có thể đăng ký username `"dawn"` để chiếm quyền tạo hóa đơn doanh nghiệp (`CreateInvoiceBottomSheet`).
  - Ngược lại, nếu chặn đăng ký `"dawn"` và bỏ seed `"dawn"`, thì toàn bộ UI "Cổng Doanh Nghiệp · Tạo hóa đơn" (`ServicesHubFragment.kt:161-228`) sẽ trở thành tính năng chết ở Release trừ khi có thiết kế vai trò mới.
  - Ngoài ra, có **3 chỗ fallback nguy hiểm `.ifEmpty { "dawn" }`** trong mã nguồn mà `report_sec.md` chưa nhắc: `BillsHubFragment.kt:122`, `CreateInvoiceBottomSheet.kt:61,118`, `ReceiveMoneyFragment.kt:68`.

### 3.3. Nhập nhằng giữa Mật khẩu tài khoản và PIN ứng dụng 6 số (`logic_s3c.md` §2, `plan_s3c.md` P1)
- Hiện `LoginActivity.kt` và `RegisterDialog.kt` đăng nhập bằng **username + password**, còn `P2PTransferBottomSheet.kt:272-298` xác thực dự phòng bằng **`user.passwordHash`** (và chưa có rate-limit/lockout).
- `logic_s3c.md` §2 yêu cầu tạo thêm **PIN ứng dụng >= 6 chữ số** nhưng chưa làm rõ:
  1. Khi hết 3 phút bất hoạt (`SEC-08`) hoặc mở lại app, người dùng mở khóa bằng **PIN ứng dụng** hay **mật khẩu tài khoản**? Hiện `activity_login.xml` chưa có màn hình/bàn phím PIN.
  2. `logic_s3c.md` nói lưu verifier PIN trong *"kho được Keystore bảo vệ"*: nếu lưu trong `SessionManager` (`financier_session`), khi người dùng bấm Đăng xuất (`ProfileFragment.kt:89` gọi `clearSession()`), PIN sẽ bị xóa mất! Còn nếu lưu theo từng `userId` (trong `UserEntity` hoặc kho prefs theo `userId`), thì `AppDatabase` đã phải mở ở `LoginActivity` trước khi xác thực xong.
  3. Chưa quy định rõ `P2PTransferBottomSheet` khi hủy sinh trắc sẽ xác nhận bằng PIN ứng dụng hay mật khẩu hồ sơ.

### 3.4. `BIOMETRIC_STRONG` + `CryptoObject` có thể làm mất sinh trắc trên thiết bị yếu (`S02`, `logic_s3c.md` §2)
- `LoginActivity.kt:98`, `ProfileFragment.kt:103`, và **`P2PTransferBottomSheet.kt:236`** (bị sót trong `report_sec.md`) đều đang dùng `BIOMETRIC_WEAK`.
- Chuyển sang `BIOMETRIC_STRONG` + `CryptoObject` khả thi về API trên `minSdk 30`, nhưng trên thiết bị chỉ có nhận diện khuôn mặt Class 2 (Weak) hoặc emulator chưa cấu hình Class 3 fingerprint, tính năng sinh trắc sẽ không bật được — cần chấp nhận fallback sang PIN/mật khẩu và xử lý luôn tại `P2PTransferBottomSheet.kt:236, 260-264` (nơi đang thiếu cả `setAllowedAuthenticators` lẫn `CryptoObject`).
- Ngoài ra, `CryptoObject` phải thực sự giải mã/mở khóa một bí mật phiên (unlock key/token) chứ không chỉ gọi cho có, nếu không bước kiểm tra vẫn có thể bị bỏ qua nếu có tác động runtime.

### 3.5. Thứ tự giai đoạn trong `plan_s3c.md` chưa tối ưu rủi ro
- **Trì hoãn `SEC-01` (xóa dữ liệu thẻ cũ trong DB) sang P2:** Ở P0 chỉ bỏ input trên UI, nghĩa là bản nâng cấp vẫn giữ cột `card_pin` và `card_number` đầy đủ trong DB v5 suốt P0 và P1. Xóa/ẩn cột này bằng migration đơn giản nên làm sớm ở P1 (hoặc tách migration nhẹ trước khi tái cấu trúc sổ cái).
- **Trì hoãn `SEC-13` (`backup_rules.xml` & `data_extraction_rules.xml`) sang P3:** Đây là cấu hình XML nhỏ, nhưng nếu thiếu `<device-transfer>` khi người dùng đổi máy Android 12+, `financier_session.xml` (do `EncryptedSharedPreferences` tạo) bị chép sang máy mới thiếu Android Keystore key cũ -> ném ngoại lệ khi mở prefs -> kích hoạt fallback sang `SharedPreferences` không mã hóa trong `SessionManager.kt:37-40`! Cần xử lý `SEC-13` ngay ở **P0/P1**.
- **Trì hoãn `SEC-12` (WebView) và `SEC-16` (Nearby ATM) tới P5:** Hai lỗi này độc lập hoàn toàn với DB migration hay AI Gateway, có thể xử lý gọn ngay ở P1 hoặc P2 thay vì dồn sang P5.

### 3.6. Thiếu đánh giá phạm vi khi chuyển `Double` -> đơn vị nhỏ nhất (`Long`) và `F05` danh mục động (`plan_s3c.md` P2–P3, `logic_s3c.md` §3–4)
- **Tiền tệ (`Double` -> `Long`):** `logic_s3c.md` §3 chỉ nhắc tới giao dịch (`TransactionEntity`), nhưng `FinancialAccountEntity.initialBalance`, `BudgetEntity.limitAmount`, và `InvoiceEntity.amount` đều đang là `Double`. Ngoài ra VND có 0 chữ số thập phân còn USD có 2 chữ số thập phân (cents), nên nếu lưu đơn vị nhỏ nhất (`Long`) thì `CurrencyFormatter`, `AddTransactionBottomSheet` (có nút dấu `.`), `P2PTransferBottomSheet`, `BillsHubFragment` và `ReportExportHelper` đều phải hỗ trợ scale theo từng mã tiền tệ.
- **Danh mục (`F05`):** Trong `AddTransactionBottomSheet.kt:190-214`, 12 danh mục chi tiêu đang gắn cứng vào 12 nút XML (`btnCatFood`..`btnCatOthers`), thu nhập ép cứng `category = "income"` (dòng 286), `AddBudgetDialog.kt:19-22` và `TransactionAdapter.kt:124-145` cũng hardcode `when (category)`. Làm CRUD danh mục theo hồ sơ đòi hỏi refactor UI + Adapter sang danh sách động từ `CategoryEntity`.

---

## 4. Các lỗi & lỗ hổng trong mã nguồn bị sót trong 4 tài liệu

1. **`EntertainmentHubFragment` — Bơm tiền giả vô hạn & lưu streak toàn cục (`SharedPreferences` thường):**
   - `EntertainmentHubFragment.kt:101`: dùng `getSharedPreferences("financier_entertainment", Context.MODE_PRIVATE)` **dùng chung cho mọi hồ sơ** trên máy (giống lỗi `crypto_watch_only` ở `SEC-15`).
   - `EntertainmentHubFragment.kt:190-245, 323-342`: Vòng quay may mắn (`spinWheel()`) **không có giới hạn lượt quay/ngày** và gọi `rewardCash(...)` để chèn thẳng giao dịch `INCOME` thật (10k/50k/100k) vào `AppDatabase`! Người dùng có thể quay liên tục để làm sai lệch số dư, báo cáo và ngữ cảnh AI.
2. **Lỗ hổng nhập `Double.NaN` vượt qua kiểm tra `<= 0`:**
   - Trong Kotlin/IEEE-754, `Double.NaN <= 0` và `Double.NaN > available` đều trả về `false`.
   - Các điểm bị ảnh hưởng: `P2PTransferBottomSheet.kt:211-219`, `AddTransactionBottomSheet.kt:268`, `CreateInvoiceBottomSheet.kt:108`, `AddBudgetDialog.kt:47`. Nếu giá trị là `NaN`/`Infinity` (vd qua dán chuỗi hoặc deep link QR `financier://transfer?amount=NaN` tại `QrScanFragment.kt:87`), kiểm tra số dư và số dương bị vượt qua.
3. **`LoginActivity.kt:235-238` — Tự động đăng nhập nhầm hồ sơ khi sai username ở bước tái xác thực:**
   - Đoạn `db.userDao().getUserByUsername(username) ?: if (SessionManager.isLoggedIn(...)) db.userDao().getUserById(...)` khiến nếu phiên đã đăng nhập (user A) và user gõ một `username` không tồn tại nhưng nhập đúng mật khẩu của A, hệ thống vẫn cho qua!
4. **`SessionManager.clearSession()` xóa mất khóa Gemini cá nhân khi đăng xuất thông thường:**
   - `ProfileFragment.kt:89` gọi `SessionManager.clearSession()`, mà `clearSession()` (`SessionManager.kt:64-66`) gọi `.clear()` xóa sạch toàn bộ `financier_session`, bao gồm cả `KEY_CUSTOM_GEMINI_KEY`. Cần tách khóa Gemini theo `userId` (xóa khi chuyển profile hoặc khi user chủ động xóa, không mất nhầm hoặc lẫn giữa A và B).
5. **Lỗi tin cậy và sai lệch số tiền ở luồng SMS (`SmsReceiver.kt` & `BankSmsParser.kt`):**
   - `SmsReceiver.kt:49` chạy `CoroutineScope(Dispatchers.IO).launch` **mà không dùng `goAsync()`** -> Android có thể thu hồi tiến trình trước khi lưu DB xong.
   - `SmsReceiver.kt:114` gọi `notificationManager.notify(...)` không kiểm tra quyền `POST_NOTIFICATIONS` (targetSdk 34).
   - `BankSmsParser.kt:51` xử lý `replace(",", "").replace(".", "")` — nếu tin nhắn ngân hàng có phần thập phân như `150,000.00 VND` hoặc `12.50 USD`, logic này xóa dấu `.` làm số tiền tăng gấp **100 lần** (`15,000,000`).
6. **`ArticleReaderActivity.kt` & `FinancialNewsManager.kt` (`SEC-12` còn thiếu):**
   - `ArticleReaderActivity.kt:104` cho phép **`http://` cleartext** trong `shouldOverrideUrlLoading`, không tắt `allowContentAccess = false`, và dùng `view?.loadUrl(url)` thay vì giới hạn điều hướng top-level HTTPS.
   - `FinancialNewsManager.kt:76` lưu cache tin tức (gồm URL bài viết) trong `SharedPreferences` không mã hóa và chưa kiểm tra URL trước khi lưu/mở.
   - `MainActivity.kt:152, 176` chuyển tiếp lại `intent?.extras` mỗi lần timeout sang `LoginActivity`, dễ làm chạy lại `navigate_to` cũ sau khi mở khóa.
7. **`GeminiApiService.kt:12` gửi API key qua query URL & model `gemini-1.5-flash`:**
   - Google Gemini API hỗ trợ truyền key qua header `@Header("x-goog-api-key")`, an toàn hơn `@Query("key")` (giảm lộ key trong URL log).
   - `Constants.GEMINI_MODEL = "gemini-1.5-flash"` (`GeminiApiService.kt:10`) cần kiểm tra lại khả dụng ở thời điểm 2026 trước khi triển khai P4 Cloud.
8. **Thiếu phạm vi `.apk-download/` trong `SEC-03`:**
   - Ngoài `serve_apk.js` và `Financier.apk`, trong workspace còn `.apk-download/serve-apk.cjs`, `.apk-download/server.js`, và `.apk-download/financier-debug.apk` (SHA-256 `94264C54F0C131F1009246347465A9A3F6EBEEC65B8FA071D00E1B9441F77D33`) cũng phục vụ APK debug qua HTTP cổng `8000` trên `0.0.0.0`.
9. **Race condition khởi tạo DB & chênh lệch lọc ngày:**
   - `LoginActivity.kt:46` gọi `AppDatabase.getDatabase(this)` trên Main thread; `AppDatabase.kt:61-66` chạy `seedIfEmpty()` bất đồng bộ không đồng bộ hóa với màn hình đăng nhập.
   - `ReportsViewModel.kt:161` dùng `TimeFilter.WEEK` lùi `DAY_OF_YEAR - 7` giữ nguyên giờ/phút hiện tại, khác với `DashboardViewModel` lấy từ `00:00:00` đầu ngày.
   - `AddTransactionBottomSheet.kt` không có UI chọn tài khoản nguồn (nếu Dashboard đang chọn "Tất cả tài khoản" `-1L`, giao dịch mới tự ghi vào tài khoản đầu tiên mà người dùng không thấy trước).

---

## 5. Đề xuất điều chỉnh lộ trình trước khi thực hiện

| Bước | Điều chỉnh đề xuất so với `plan_s3c.md` |
|---|---|
| **Tiền điều kiện (Trước P0)** | Khôi phục `gradle/wrapper/gradle-wrapper.properties` về `gradle-8.13-bin.zip` (hoặc nâng cấp tương thích AGP/Gradle) và xác nhận `.\gradlew.bat testDebugUnitTest` chạy xanh trên máy. |
| **P0 (Giảm rủi ro ngay)** | Bỏ thu `cardPin` & số thẻ đầy đủ trên UI; tắt `HttpLoggingInterceptor.Level.BODY`; loại `BuildConfig.GEMINI_API_KEY` khỏi release; thiết lập ký release (qua `local.properties`/env, không commit keystore); sửa `backup_rules.xml` & `data_extraction_rules.xml` (`SEC-13`); **quyết định rõ số phận cổng doanh nghiệp `@dawn` ở Release** (bỏ/ẩn hoàn toàn ở Release + chặn fallback `.ifEmpty { "dawn" }`, hoặc phân quyền theo `role` thay vì username `"dawn"`). |
| **P1 (Phiên, quyền & cô lập hồ sơ)** | Bỏ fallback plaintext trong `SessionManager.getPrefs()`; sửa khóa phiên 3 phút (`SEC-08`) + `FLAG_SECURE`; sửa `LoginActivity` (`SEC-09`, bỏ fallback `getUserById`); nâng cấp KDF (PBKDF2-HMAC-SHA256) + lockout bền vững; xác định rõ UX **Mật khẩu vs PIN ứng dụng** và mức sinh trắc (`BIOMETRIC_STRONG` + `CryptoObject` cho cả `LoginActivity` và `P2PTransferBottomSheet`); cô lập `KEY_CUSTOM_GEMINI_KEY`, `crypto_watch_only`, `financier_entertainment` và widget theo `userId`/trạng thái khóa; siết quyền đọc/thanh toán hóa đơn (`SEC-05`). |
| **P2 (DB, Sổ cái & SMS)** | Sinh khóa SQLCipher 256-bit ngẫu nhiên bọc bằng Android Keystore (`SEC-02`); migration `v5 -> v6` (bật `exportSchema`, xóa `card_pin`, mask `card_number`, đối soát tổng); **khuyến nghị bỏ S04 mã hóa cấp trường `amount`/`note`** để giữ hiệu năng và truy vấn SQL; đưa P2P/Bills vào Room `@Transaction` + kiểm tra `isFinite()` + chặn lệch tiền tệ; sửa `SmsReceiver` (`goAsync()`, liên kết đúng tài khoản, chống trùng theo profile) và `BankSmsParser` (dấu `.` thập phân); giới hạn thưởng `EntertainmentHubFragment`. |
| **P3 (Chức năng & Backup/Restore)** | Lọc nâng cao + danh mục động `CategoryEntity` (`F02`, `F05`); cảnh báo ngưỡng ngân sách (`F04`); chọn tài khoản trong `AddTransactionBottomSheet`; **sao lưu/khôi phục mã hóa AEAD** bằng file + mật khẩu phục hồi PBKDF2 (`F07`, `S11`) hoàn toàn on-device. |
| **P4 (AI an toàn theo mô hình phù hợp)** | Thực hiện với mô hình **On-Device + BYOK Gemini** (dùng header `x-goog-api-key`, công tắc Local/Cloud độc lập, 0 request mạng khi chọn Local, lọc PII đầu vào/ra, xác nhận native cho 2 thao tác thêm giao dịch / sửa ngân sách, rate-limit phía client). **Tạm bỏ/hoãn** phần AI Gateway backend, quota server và SPKI pinning cho tới khi có backend riêng. |
| **P5 (Bề mặt ngoài & Phát hành)** | Thực tế nên làm sớm `SEC-12` (WebView HTTPS + allowlist + tắt `allowContentAccess` + chặn Intent thừa) và `SEC-16` (giảm độ chính xác tọa độ gửi Overpass, bỏ tạo tọa độ ATM giả); thêm cảnh báo Developer Options/Root cục bộ mức tư vấn (không Play Integrity); rà soát ProGuard/R8 và kiểm chứng APK release cuối. |
