# Đề xuất ý tưởng tối ưu hiệu suất màn hình – Financier

**Đầu vào:** bảng baseline B1–B13 trong `report_hsmhtruoc.md` (commit `b4a9585`, thiết bị tầm trung, 2.000 giao dịch).
**Ngày:** 03/12/2026

> **Nguyên tắc dự đoán:** mỗi dự đoán được tính **độc lập**, giả định *chỉ* áp dụng ý tưởng đó lên app ở trạng thái baseline. Không dự đoán nào dựa trên kết quả của ý tưởng khác. Vì vậy **không được cộng dồn** các con số giữa các ý tưởng: nhiều chi phí chồng lên nhau (ví dụ cả Ý tưởng 1 và 2 đều rút ngắn B1).
>
> Mọi con số là ước lượng từ phân tích tĩnh, và sẽ được xác nhận bằng đo đạc ở phiên S0/S4 của kế hoạch.

---

## Cách chấm "Điểm hiệu suất dự đoán" (để so sánh các ý tưởng)

Mỗi ý tưởng được ước lượng **% cải thiện so với baseline** trên 7 nhóm chỉ số. Trọng số phản ánh mức người dùng cảm nhận và tần suất xảy ra:

| Nhóm | Chỉ số baseline | Trọng số |
|---|---|---|
| G1 Khởi động lạnh | B1 | 20 % |
| G2 Đăng nhập → Dashboard | B2 | 15 % |
| G3 Độ nhạy chạm | B3, B4 | 25 % (xảy ra hàng trăm lần mỗi phiên) |
| G4 Giật khung tổng thể | B11 | 10 % |
| G5 Quay lại / chuyển tab | B6, B7 | 15 % |
| G6 Danh sách & tìm kiếm | B8, B10 | 10 % |
| G7 Bộ nhớ / APK / ảnh | B9, B12 | 5 % |

**Điểm = Σ (trọng số × % cải thiện của nhóm)**, thang 0–100 (100 = đưa mọi chỉ số về 0).

---

## Ý tưởng 1 – Bộ nhớ đệm phiên trong RAM (`SessionCache`) và cache kho mã hóa

**Giải quyết:** P1, P3 (một phần P10).

**Nội dung:**
1. `AuthVault.openEncryptedPrefs` giữ **một instance duy nhất cho mỗi tên kho** (lazy, thread-safe). `MasterKey` chỉ dựng một lần. Khi gặp `SecureStorageException` thì xoá cache và ném lỗi ra như cũ (fail-closed).
2. `SessionManager` giữ một `SessionSnapshot` bất biến trong `AtomicReference` gồm userId, username, displayName, role, isLoggedIn, isLocked, hasToken, lastActivityElapsed, backgroundedElapsed. **Mọi lệnh đọc lấy từ RAM** (O(1), không mã hoá/giải mã).
3. `bootCount` đọc **một lần cho mỗi tiến trình**, vì giá trị chỉ đổi khi khởi động lại máy, và lúc đó tiến trình cũng chết.
4. Ghi:
   - `lockSession`, `clearSession`, `unlockSession`, `saveSession` vẫn `commit()` đồng bộ như hiện nay (giữ ngữ nghĩa bảo mật) **và** cập nhật snapshot trong cùng một khối đồng bộ.
   - `recordUserActivity` chỉ cập nhật RAM. Việc ghi xuống đĩa được **gộp lại tối đa mỗi 15 giây** và luôn ghi ở `onPause/onStop`, trên luồng nền. Nếu tiến trình chết, giá trị trên đĩa *cũ hơn* thực tế, nên app khoá **sớm hơn chứ không muộn hơn** (an toàn).
5. `MainActivity.onUserInteraction` chỉ còn: cập nhật timestamp trong RAM + `postDelayed` của Handler.

**Dự đoán (độc lập, so với baseline):**

| Chỉ số | Baseline | Dự đoán | Thay đổi |
|---|---|---|---|
| B3 main thread mỗi lần chạm | 15–45 ms | **0,05–0,3 ms** | **−98 %** |
| B4 khung rớt mỗi lần chạm | 2–5 | **0** | −100 % |
| B5 mở kho mã hóa trên main (khởi động → Dashboard) | 15–20 lần, 100–300 ms | **1 lần, 10–30 ms** | −90 % |
| B1 khởi động lạnh | 1,0–1,6 s | 0,88–1,40 s | −12 % |
| B2 đăng nhập → Dashboard | 1,2–2,0 s | 1,1–1,85 s | −8 % |
| B7 chuyển tab | 150–300 ms | 125–255 ms | −15 % |
| B11 janky frames | 10–20 % | **4–9 %** | −55 % |

**Điểm:** 0,20×12 + 0,15×8 + 0,25×98 + 0,10×55 + 0,15×15 + 0,10×3 + 0,05×0 = **≈ 36**

**Công sức:** 4–6 ngày công. **Rủi ro:** trung bình (đụng tới logic khoá phiên). Bộ test bảo mật P1–P5 hiện có giúp kiểm soát rủi ro này.

---

## Ý tưởng 2 – Tái cấu trúc mở cơ sở dữ liệu SQLCipher

**Giải quyết:** P2, P9, P12 (phần splash).

**Nội dung:**
1. Chuyển passphrase sang **dạng khóa thô** `x'<64 hex>'`. Khóa đã là 256 bit ngẫu nhiên, nên SQLCipher **bỏ qua PBKDF2** mà vẫn an toàn. Cần một lần `PRAGMA rekey` di trú, tái sử dụng cơ chế checkpoint có sẵn của `DatabaseRekeyCoordinator`.
2. Bỏ lần mở xác minh riêng (`canOpenWithPassphrase`). Đọc `user_version` ngay trên kết nối của Room.
3. Không gọi `getDatabase` trên main thread nữa. Khởi tạo DB trên luồng nền ngay khi tiến trình bắt đầu và dùng **SplashScreen API** giữ splash tới khi sẵn sàng.
4. `PRAGMA foreign_key_check` chỉ chạy sau migration hoặc một lần mỗi 24 giờ trên luồng nền. `UPDATE users` thu hồi quyền demo chỉ chạy khi có cờ "chưa thu hồi".

**Dự đoán (độc lập):**

| Chỉ số | Baseline | Dự đoán | Thay đổi |
|---|---|---|---|
| B1 khởi động lạnh | 1,0–1,6 s | **0,45–0,70 s** | −55 % |
| B2 đăng nhập → Dashboard | 1,2–2,0 s | **0,65–1,1 s** | −45 % |
| B3/B4 chạm | 15–45 ms | không đổi | 0 % |
| B11 janky frames | 10–20 % | 9,5–19 % | −5 % |
| B6/B7 | – | gần như không đổi (chỉ cải thiện khi tiến trình được khôi phục) | ~2 % |

**Điểm:** 0,20×55 + 0,15×45 + 0 + 0,10×5 + 0,15×2 = **≈ 19**

**Công sức:** 6–8 ngày công. **Rủi ro:** **cao**. Rekey dữ liệu tài chính của người dùng thật cần kịch bản khôi phục và kiểm thử nâng cấp từ v5 đến v9.

---

## Ý tưởng 3 – Dashboard tính toán gia tăng, không phát lại hiệu ứng

**Giải quyết:** P4, một phần P7.

**Nội dung:**
1. Thay `getAllTransactionsSync` và vòng lặp `BigDecimal` bằng **truy vấn tổng hợp SQL** gộp theo `account_id`/`type` (vẫn quy đổi tiền tệ trên vài dòng kết quả thay vì hàng nghìn dòng). Gộp 5 truy vấn vào một `@Transaction`.
2. Dùng `Flow` từ Room với `distinctUntilChanged()` thay cho `loadData()` ở `onResume`. Chỉ tính lại khi bảng thực sự thay đổi.
3. Chỉ gán `_selectedAccountId` khi giá trị khác, để tránh `switchMap` truy vấn lại.
4. `animateY` và `scheduleLayoutAnimation` chỉ chạy **lần đầu tiên trong phiên**.
5. Hiển thị skeleton hoặc giá trị cache cuối cùng thay vì "0 ₫".

**Dự đoán (độc lập):**

| Chỉ số | Baseline | Dự đoán | Thay đổi |
|---|---|---|---|
| B6 Dashboard onResume | 60–150 ms + 800 ms animation | **0 ms khi không đổi dữ liệu; 10–25 ms khi đổi**, không animation | −80 % |
| B7 chuyển tab về Dashboard | 150–300 ms | 100–200 ms | −35 % |
| B2 đăng nhập → Dashboard | 1,2–2,0 s | 1,0–1,7 s | −15 % |
| B10 số lần bind lại toàn bộ | 3 + 1 | 1 | −66 % |
| B11 janky frames | 10–20 % | 8,5–17 % | −15 % |

**Điểm:** 0,15×15 + 0,10×15 + 0,15×60 + 0,10×30 = **≈ 16**

**Công sức:** 3–4 ngày công. **Rủi ro:** thấp–trung bình (phải giữ đúng phép quy đổi tiền tệ chính xác, có test sẵn).

---

## Ý tưởng 4 – Màn Giao dịch: Paging 3, lọc trong SQL, debounce tìm kiếm

**Giải quyết:** P5.

**Nội dung:** truy vấn `PagingSource` có điều kiện lọc type/account/period/category trong `WHERE`. Tìm kiếm dùng `LIKE` trên cột chuẩn hoá (hoặc FTS4) với debounce 250 ms qua `Flow` và `flatMapLatest`, chạy trên `Dispatchers.Default/IO`. Adapter chuyển sang `PagingDataAdapter`.

**Dự đoán (độc lập):**

| Chỉ số | Baseline | Dự đoán | Thay đổi |
|---|---|---|---|
| B8 main thread mỗi ký tự (2k / 10k GD) | 5–15 ms / 30–80 ms | **< 1 ms / < 1 ms** | −90 % trở lên |
| Bộ nhớ danh sách Giao dịch (10k GD) | ~6–10 MB entity | ~0,5–1 MB (3 trang) | −85 % |
| Mở tab Giao dịch | 150–300 ms | 100–200 ms | −30 % |
| B11 janky frames | 10–20 % | 9–18 % | −10 % |

**Điểm:** 0,10×50 + 0,05×20 + 0,15×10 + 0,10×10 = **≈ 8,5**

**Công sức:** 4–5 ngày công. **Rủi ro:** trung bình. Hiện tìm kiếm khớp cả *tên danh mục đã dịch*, nên cần cột tìm kiếm phi chuẩn hoá hoặc join với bảng danh mục.

---

## Ý tưởng 5 – Baseline Profile và Startup Profile (AOT)

**Giải quyết:** P12.

**Nội dung:** thêm module `:baselineprofile` (Macrobenchmark + `BaselineProfileRule`) ghi lại các hành trình: khởi động → Login → Dashboard, chuyển 5 tab, cuộn danh sách. Thêm `androidx.profileinstaller` và bật R8 full mode.

**Dự đoán (độc lập):**

| Chỉ số | Baseline | Dự đoán | Thay đổi |
|---|---|---|---|
| B1 khởi động lạnh | 1,0–1,6 s | 0,75–1,2 s | −25 % |
| B2 đăng nhập → Dashboard | 1,2–2,0 s | 0,95–1,6 s | −20 % |
| B7 lần đầu mở mỗi tab | 150–300 ms | 110–225 ms | −25 % |
| B11 janky frames | 10–20 % | 8–16 % | −20 % |
| B3 chạm | 15–45 ms | 14–43 ms | −5 % (chi phí nằm ở Keystore/IPC, không phải JIT) |

**Điểm:** 0,20×25 + 0,15×20 + 0,25×5 + 0,10×20 + 0,15×25 + 0,10×15 = **≈ 16,5**

**Công sức:** 2–3 ngày công. **Rủi ro:** rất thấp (không đổi logic).

---

## Ý tưởng 6 – Làm phẳng layout và tải lười các khối nặng

**Giải quyết:** P8.

**Nội dung:** viết lại `fragment_services_hub`, `fragment_dashboard`, `fragment_profile` bằng ConstraintLayout phẳng, bỏ `layout_weight` lồng nhau. Dùng `ViewStub` cho các khối dưới màn hình đầu tiên. Giảm elevation và dùng stroke thay bóng. Dùng `AsyncLayoutInflater` cho Services Hub.

**Dự đoán (độc lập):**

| Chỉ số | Baseline | Dự đoán | Thay đổi |
|---|---|---|---|
| B13 inflate Services Hub | 25–45 ms | 10–20 ms | −55 % |
| B7 chuyển tab Services | 150–300 ms | 115–230 ms | −25 % |
| B11 janky frames | 10–20 % | 9–18 % | −10 % (giảm overdraw) |
| B2 / B1 | – | −5 % / −3 % | – |

**Điểm:** 0,20×3 + 0,15×5 + 0,10×10 + 0,15×15 = **≈ 5**

**Công sức:** 5–7 ngày công (nhiều XML). **Rủi ro:** thấp, chủ yếu là sai lệch giao diện.

---

## Ý tưởng 7 – Ảnh, âm thanh và tần số quét

**Giải quyết:** P6, P10, P11.

**Nội dung:**
- Ảnh đại diện được **thu nhỏ về ≤ 512 px và nén WebP** khi lưu, giải mã bằng `ImageDecoder` có kích thước đích trên luồng nền.
- `anime_ambient.wav` (1,38 MB) đổi sang OGG/Opus ~100–150 KB. Dùng `prepareAsync()`.
- Bỏ ép refresh rate tối đa. Để hệ thống tự chọn (adaptive), hoặc chỉ xin tần số cao trong lúc cuộn.

**Dự đoán (độc lập):**

| Chỉ số | Baseline | Dự đoán | Thay đổi |
|---|---|---|---|
| B9 mở Profile có ảnh | 100–400 ms, ~48 MB | **< 10 ms main thread, ~1 MB** | −95 % |
| B12 âm thanh trong APK | 1,38 MB | ~0,13 MB | −90 % |
| B4 khung rớt mỗi lần chạm | 2–5 (8,3 ms/khung) | 1–3 (16,6 ms/khung khi không cuộn) | −30 % |
| B11 janky frames | 10–20 % | 7,5–15 % | −25 % |

**Điểm:** 0,25×15 + 0,10×25 + 0,05×92 = **≈ 11**

**Công sức:** 2 ngày công. **Rủi ro:** thấp. Đánh đổi: cuộn trên máy 120 Hz bớt "siêu mượt" khi hệ thống chọn 60 Hz.

---

## Ý tưởng 8 – Tinh chỉnh Adapter và formatter

**Giải quyết:** P7.

**Nội dung:** cache `NumberFormat` theo ThreadLocal hoặc theo locale. Gộp `currency`, `accountCurrencyMap` và `categories` vào một state rồi chỉ `submitList` một lần (hoặc `notifyItemRangeChanged` với payload). Tính `formatDate` một lần cho mỗi item trong lúc map dữ liệu.

**Dự đoán (độc lập):**

| Chỉ số | Baseline | Dự đoán | Thay đổi |
|---|---|---|---|
| B10 số lần bind lại toàn bộ | 3 + 1 | 1 | −66 % |
| Thời gian bind mỗi item | ~0,3–0,5 ms | ~0,15–0,3 ms | −40 % |
| B11 janky frames | 10–20 % | 9,5–19 % | −5 % |

**Điểm:** 0,10×35 + 0,10×5 + 0,15×5 = **≈ 5**

**Công sức:** 1 ngày công. **Rủi ro:** rất thấp.

---

## Bảng xếp hạng

| Hạng | Ý tưởng | Điểm hiệu suất dự đoán | Chỉ số được cải thiện mạnh nhất | Công sức | Rủi ro |
|---|---|---|---|---|---|
| 🥇 1 | **Ý tưởng 1 – SessionCache** | **≈ 36** | B3 −98 %, B4 −100 %, B11 −55 % | 4–6 ngày | Trung bình |
| 🥈 2 | Ý tưởng 2 – Tái cấu trúc mở SQLCipher | ≈ 19 | B1 −55 %, B2 −45 % | 6–8 ngày | Cao |
| 🥉 3 | Ý tưởng 5 – Baseline Profile | ≈ 16,5 | B1 −25 %, B7 −25 % | 2–3 ngày | Rất thấp |
| 4 | Ý tưởng 3 – Dashboard gia tăng | ≈ 16 | B6 −80 % | 3–4 ngày | Thấp–TB |
| 5 | Ý tưởng 7 – Ảnh / âm thanh / refresh rate | ≈ 11 | B9 −95 %, B12 −90 % | 2 ngày | Thấp |
| 6 | Ý tưởng 4 – Paging + tìm kiếm SQL | ≈ 8,5 | B8 −90 % | 4–5 ngày | Trung bình |
| 7 | Ý tưởng 6 – Làm phẳng layout | ≈ 5 | B13 −55 % | 5–7 ngày | Thấp |
| 8 | Ý tưởng 8 – Adapter/formatter | ≈ 5 | B10 −66 % | 1 ngày | Rất thấp |

**Kết luận:** **Ý tưởng 1 (SessionCache)** có điểm hiệu suất dự đoán cao nhất. Lý do là nó xoá chi phí nằm trên **đường nóng nhất của app**: mỗi lần chạm, mỗi lần bắt đầu cuộn, mỗi lần mở màn hình. Đây đúng là cảm giác "chậm nửa nhịp" mà người dùng mô tả trong `report_hsmhtruoc.md`. Kế hoạch triển khai chi tiết nằm trong `plan_toiuumh.md`.

*Gợi ý thứ tự cho các vòng sau (ngoài phạm vi kế hoạch này):* Ý tưởng 5 và 8 chi phí thấp, có thể làm song song bất cứ lúc nào. Ý tưởng 2 cho mức giảm khởi động lớn nhất nhưng cần một đợt kiểm thử di trú dữ liệu riêng.
