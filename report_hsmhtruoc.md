# Báo cáo hiệu suất màn hình – Hiện trạng (TRƯỚC tối ưu)

**Dự án:** Financier – Smart Finance Management (Android, Kotlin, View system + ViewBinding)
**Nguồn:** https://github.com/dawn2819/Financier – commit `b4a9585` (29/11/2026)
**Ngày quét:** 03/12/2026
**Phạm vi:** khởi động app, đăng nhập → Dashboard, chuyển tab, danh sách giao dịch, tìm kiếm, màn hình Profile/Services, tài nguyên ảnh hưởng tới vẽ giao diện.

> **Phương pháp và giới hạn.** Đây là phân tích **tĩnh** (đọc toàn bộ ~20.500 dòng Kotlin trong `app/src/main` và 42 layout XML), **chưa chạy trên thiết bị thật**. Mọi con số thời gian là **ước lượng** dựa trên chi phí điển hình của từng thao tác (PBKDF2, Android Keystore, SQLCipher, inflate view…) trên thiết bị tham chiếu bên dưới. Phiên S0 trong `plan_toiuumh.md` đo lại bằng Macrobenchmark/Perfetto để xác nhận.
>
> **Thiết bị tham chiếu:** Android 13, máy tầm trung (Snapdragon 680 / Helio G88, RAM 4–6 GB, màn hình 90–120 Hz). **Dữ liệu tham chiếu:** 1 người dùng, 3 tài khoản, **2.000 giao dịch** (khoảng 1 năm sử dụng); có ghi thêm kịch bản 10.000 giao dịch khi cần.

---

## 1. Tóm tắt nhanh

| # | Vấn đề | Mức độ | Màn hình bị ảnh hưởng |
|---|---|---|---|
| P1 | Mỗi lần chạm màn hình đều mở lại EncryptedSharedPreferences **3 lần** trên main thread | 🔴 Nghiêm trọng | **Tất cả** (mọi lần chạm, mọi lần bắt đầu cuộn) |
| P2 | Mở SQLCipher **2 lần**, mỗi lần chạy PBKDF2 256.000 vòng; lần đầu chạy trên **main thread** của LoginActivity | 🔴 Nghiêm trọng | Khởi động, Login → Dashboard |
| P3 | Hơn 130 lời gọi `SessionManager.get*/is*` trong 26 file UI, mỗi lời gọi lại tạo MasterKey + EncryptedSharedPreferences | 🟠 Cao | Mở mọi màn hình |
| P4 | Dashboard nạp lại **toàn bộ** giao dịch ở mỗi `onResume`, phát lại animation biểu đồ 800 ms và animation danh sách | 🟠 Cao | Dashboard |
| P5 | Màn Giao dịch lọc toàn bộ danh sách trên main thread ở **mỗi ký tự** gõ, không có debounce | 🟠 Cao (tăng theo dữ liệu) | Giao dịch / Tìm kiếm |
| P6 | Ảnh đại diện lưu nguyên bản (không thu nhỏ) và giải mã bằng `setImageURI` trên main thread | 🟠 Cao | Profile |
| P7 | Adapter gọi `notifyDataSetChanged()` 3 lần khi vào màn hình; tạo `NumberFormat` mới ở mỗi lần bind | 🟡 Trung bình | Dashboard, Giao dịch |
| P8 | Layout nặng: `fragment_services_hub` 125 view, 17 card có elevation, 28 `layout_weight`, sâu 8 cấp | 🟡 Trung bình | Services Hub, Profile, Dashboard |
| P9 | Mỗi lần mở DB chạy `PRAGMA foreign_key_check` (quét toàn bộ) và `UPDATE users` | 🟡 Trung bình (tăng theo dữ liệu) | Khởi động |
| P10 | Ép tần số quét tối đa (120 Hz) → ngân sách khung hình chỉ 8,3 ms, mọi chỗ chậm trên đều lộ ra rõ hơn | 🟡 Trung bình | Tất cả |
| P11 | Nhạc nền WAV 1,38 MB không nén, `MediaPlayer.create` (prepare đồng bộ) trên main thread ở mỗi `onResume` | 🟢 Thấp/Trung bình | MainActivity |
| P12 | Không có SplashScreen API, Baseline Profile hay Startup Profile | 🟢 Thấp/Trung bình | Khởi động, lần đầu mở màn hình |

---

## 2. Bảng thông số hiệu suất ban đầu (baseline)

Các chỉ số dưới đây là **mốc gốc**. Mọi dự đoán trong `report_ytuongtoiuu.md` đều so với bảng này.

| Mã | Thông số | Ước lượng hiện tại (tầm trung, 2.000 GD) | Máy yếu / 10.000 GD | Mục tiêu khuyến nghị |
|---|---|---|---|---|
| **B1** | Khởi động lạnh → màn Login hiển thị (TTID) | **1,0 – 1,6 s** | 1,8 – 3,0 s | < 0,6 s |
| **B2** | Bấm "Đăng nhập" → Dashboard có đủ số liệu | **1,2 – 2,0 s** | 2,0 – 3,5 s | < 0,8 s |
| **B3** | Thời gian main thread bị chiếm ở **mỗi lần chạm** | **15 – 45 ms** | 30 – 80 ms | < 1 ms |
| **B4** | Số khung hình bị rớt ở mỗi lần chạm (120 Hz) | **2 – 5 khung** | 4 – 9 khung | 0 |
| **B5** | Số lần mở EncryptedSharedPreferences trên main thread (khởi động → Dashboard) | **~15 – 20 lần ≈ 100 – 300 ms** | 200 – 500 ms | ≤ 1 lần |
| **B6** | Dashboard `onResume` (quay lại từ màn khác): thời gian truy vấn + tính toán | **60 – 150 ms** (IO) + 800 ms animation phát lại | 200 – 500 ms | < 30 ms, không phát lại animation |
| **B7** | Chuyển tab → nội dung đầy đủ (Dashboard / Services Hub) | **150 – 300 ms** | 300 – 600 ms | < 120 ms |
| **B8** | Thời gian main thread mỗi ký tự gõ ở ô tìm kiếm | **5 – 15 ms** | **30 – 80 ms** | < 4 ms |
| **B9** | Mở Profile có ảnh đại diện chụp từ camera (12 MP) | **100 – 400 ms** đứng hình, ~48 MB bitmap | có thể OOM | < 16 ms, < 1 MB |
| **B10** | Số lần bind lại toàn bộ danh sách khi vào Dashboard | **3 × notifyDataSetChanged + 1 submitList** | – | 1 submitList |
| **B11** | Tỉ lệ khung hình giật (janky frames) khi dùng thường ngày | **~10 – 20 %** | 25 – 35 % | < 5 % |
| **B12** | Dung lượng tài nguyên âm thanh trong APK | **1,38 MB** (WAV) | – | < 150 KB |
| **B13** | Inflate layout nặng nhất (`fragment_services_hub`, 125 view) | **25 – 45 ms** | 50 – 90 ms | < 16 ms |

---

## 3. Phân tích chi tiết từng thông số

### P1 – Mỗi lần chạm mở lại kho bảo mật 3 lần (ảnh hưởng lớn nhất tới cảm giác "mượt")

`MainActivity.onUserInteraction()` (`MainActivity.kt:193`) chạy ở **mỗi lần chạm xuống** (ACTION_DOWN) và mỗi phím bấm:

```
onUserInteraction
 ├─ SessionManager.recordUserActivity()      → getPrefs() #1 + readBootCount()
 └─ resetInactivityTimer()
     └─ SessionManager.isSessionUnlocked()   → readBootCount() + getPrefs() #2
         └─ requiresReauthentication()       → readBootCount() + getPrefs() #3
```

`SessionManager.getPrefs()` (`SessionManager.kt:32`) gọi `AuthVault.openEncryptedPrefs()`, hàm này **không cache**: mỗi lần nó dựng `MasterKey.Builder(...).build()` (gọi IPC tới Android Keystore) và `EncryptedSharedPreferences.create(...)` (khởi tạo Tink, giải mã 2 keyset qua Keystore). Mỗi lần mất khoảng 5–15 ms khi đã ấm, nên 3 lần cộng thêm các lần giải mã từng giá trị cho ra **15–45 ms trên main thread ở mỗi lần chạm**.

Hệ quả:
- Ở 120 Hz (ngân sách 8,3 ms/khung) mỗi lần chạm làm **rớt 2–5 khung**. Nút bấm có ripple trễ, cuộn bắt đầu bằng một cú "khựng".
- Thao tác cuộn (fling) luôn bắt đầu bằng ACTION_DOWN, nên **cú vuốt nào cũng giật ở khung đầu**.
- `bootCount` được đọc qua `Settings.Global` tới 3 lần, dù giá trị này **không thể đổi trong vòng đời một tiến trình** (khởi động lại máy thì tiến trình cũng chết).

### P2 – SQLCipher: hai lần dẫn xuất khóa, lần đầu chạy trên main thread

- `LoginActivity.onCreate` gọi `AppDatabase.getDatabase(this)` **trên main thread** (`LoginActivity.kt:90`).
- `getDatabase` → `DatabaseRekeyCoordinator.resolvePassphraseAndMigrateIfNeeded` → `canOpenWithPassphrase()` mở DB bằng SQLiteDatabase thô chỉ để đọc `PRAGMA user_version` rồi đóng lại (lần mở 1). Room mở DB thêm một lần nữa ở truy vấn đầu tiên (lần mở 2).
- Passphrase là **64 ký tự hex ASCII** (`DatabaseKeyManager.generateRandomPassphraseBytes`), không ở dạng khóa thô `x'…'`, nên **mỗi lần mở SQLCipher 4 đều chạy PBKDF2-HMAC-SHA512 256.000 vòng** (≈ 250–700 ms trên máy tầm trung). Khóa vốn đã là 256 bit ngẫu nhiên nên việc "kéo dãn" này không tăng thêm an toàn.
- Ngoài ra còn `SQLiteDatabase.loadLibs` (nạp thư viện native, 30–60 ms) và unwrap khóa qua Keystore (20–40 ms).
- `onOpen` (`AppDatabase.kt:450-452`) chạy `PRAGMA foreign_key_check` (quét toàn bộ bảng có khóa ngoại) và `UPDATE users …` (một lần ghi) ở **mỗi lần mở** (P9).
- `DashboardViewModel` cũng gọi `getDatabase` trong constructor trên main thread (`DashboardViewModel.kt:22`). Khi hệ thống khôi phục tiến trình thẳng vào MainActivity, main thread sẽ bị chặn trọn một lần dẫn xuất khóa.

→ Đây là thành phần lớn nhất của **B1** và **B2**.

### P3 – Đọc thông tin phiên ở khắp nơi

Có **138 lời gọi `SessionManager.get…/is…`** trong 26 file thuộc `ui/`. Ví dụ `DashboardFragment.onViewCreated` gọi `getUserId()` rồi `getDisplayName()`, tức thêm 2 lần mở kho. `MainActivity.onResume` gọi `isSessionUnlocked` (2 lần mở), `clearBackgroundedAt` (1), `resetInactivityTimer` (2) và `FinanceWidgetProvider.updateAll` (phát broadcast, widget lại truy vấn DB và tin tức). Cộng cả chặng khởi động → Dashboard là **khoảng 15–20 lần mở kho, ≈ 100–300 ms trên main thread (B5)**.

### P4 – Dashboard tính lại từ đầu mỗi lần quay về

`DashboardFragment.onResume` gọi `viewModel.loadData()` (`DashboardFragment.kt:274`). Hàm này:
1. Chạy **4–5 truy vấn tuần tự**: settings, accounts, giao dịch trong tháng, **`getAllTransactionsSync` (toàn bộ lịch sử)** (`DashboardViewModel.kt:104`), giao dịch hôm nay, giao dịch 7 ngày.
2. Cộng dồn bằng `BigDecimal` trong Kotlin thay vì `SUM()` trong SQL.
3. Gán lại `_selectedAccountId.value` (`:179`) ngay cả khi giá trị không đổi. Vì vậy `switchMap` tạo một LiveData Room **mới**, truy vấn lại 5 giao dịch gần nhất, gọi `submitList` và **`scheduleLayoutAnimation()`** (`:213`): danh sách lại "rơi xuống" mỗi lần quay về.
4. Biểu đồ gọi `animateY(800)` (`:265`) ở mỗi lần cập nhật: cột lại mọc từ 0 lên.
5. LiveData `currency` và `accountCurrencyMap` phát lại, khiến adapter `notifyDataSetChanged()` thêm 2 lần.

Với 2.000 giao dịch chi phí IO khoảng 60–150 ms. Với 10.000 giao dịch là 200–500 ms. Số dư hiển thị **"0 ₫" rồi mới nhảy** lên giá trị thật.

### P5 – Tìm kiếm giao dịch lọc trên main thread

`TransactionsViewModel` giữ `getAllTransactions(userId)` (toàn bộ lịch sử) và lọc trong `MediatorLiveData.recompute()`, nghĩa là **trên main thread**. Mỗi ký tự gõ (`TransactionsFragment.kt:108`, không có debounce) sẽ:
- dựng lại `associateBy` và `indexByTypeAndCode` cho danh mục,
- gọi `lowercase()` cho note, mã danh mục và tên danh mục **của từng giao dịch** (tạo đối tượng chuỗi mới).

Kết quả là 5–15 ms mỗi ký tự với 2.000 giao dịch, **30–80 ms với 10.000 giao dịch**: gõ bị trễ chữ thấy rõ. Danh sách không phân trang nên toàn bộ entity nằm trong bộ nhớ.

### P6 – Ảnh đại diện

`ProfileFragment` chép **nguyên file ảnh gốc** (`inputStream.copyTo`, `:667`) rồi hiển thị bằng `setImageURI` (`:649`). Hàm này giải mã đồng bộ trên main thread với độ phân giải đầy đủ. Ảnh 12 MP (4000×3000 ARGB) chiếm ≈ 48 MB, đứng hình 100–400 ms và có nguy cơ OOM trên máy 3–4 GB RAM.

### P7 – Adapter danh sách

- `updateAccountCurrencyMap`, `updateDisplayCurrency`, `updateCategories` đều gọi `notifyDataSetChanged()` (`TransactionAdapter.kt:32/37/43`), khiến danh sách bind lại toàn bộ 3 lần và làm hỏng animation của `ListAdapter`.
- `onBindViewHolder` gọi `DateFormatter.formatDate` 2 lần mỗi item. `CurrencyFormatter.format` tạo `NumberFormat.getNumberInstance(Locale("vi","VN"))` mới ở **mỗi lần bind** (`CurrencyFormatter.kt:23`), trong khi đây là đối tượng khá nặng.
- Phần tốt: đã dùng `ListAdapter` + DiffUtil (diff chạy nền), có cache màu và cache `SimpleDateFormat` bằng ThreadLocal.

### P8 – Độ phức tạp layout

| Layout | Số view | Độ sâu | Card | LinearLayout | layout_weight | View có elevation |
|---|---|---|---|---|---|---|
| fragment_services_hub | **125** | 8 | 17 | 39 | **28** | 17 |
| fragment_profile | 77 | 6 | 3 | 23 | 17 | 3 |
| fragment_dashboard | 61 | **9** | 7 | 19 | 10 | 8 |
| bottomsheet_add_transaction | 52 | 8 | 4 | 14 | 8 | 4 |
| fragment_bills_hub | 47 | 8 | 2 | 18 | 10 | 2 |

LinearLayout lồng nhau có `layout_weight` phải đo 2 lần mỗi cấp. 17 card có elevation tạo nhiều lớp bóng cần vẽ (overdraw). Navigation Component tạo lại view mỗi lần chuyển tab, nên chi phí inflate (B13) lặp lại liên tục.

### P9 – Kiểm tra toàn vẹn ở mỗi lần mở DB
`PRAGMA foreign_key_check` quét toàn bộ, chi phí tăng tuyến tính theo số giao dịch. Kèm theo đó là một lệnh `UPDATE` ghi vào DB ở mỗi lần mở (bản release).

### P10 – Ép tần số quét tối đa
`requestHighRefreshRate()` (`MainActivity.kt:109`, cũng có trong LoginActivity) chọn chế độ có refresh rate cao nhất. Ngân sách khung hình vì thế giảm từ 16,6 ms xuống 8,3 ms, mọi điểm nghẽn ở trên **dễ rớt khung hơn gấp đôi**. Màn hình còn tốn thêm khoảng 10–20 % điện ngay cả khi giao diện đứng yên.

### P11 – Âm thanh
`anime_ambient.wav` nặng 1,38 MB (PCM không nén, chiếm phần đáng kể trong APK). `MediaPlayer.create` gọi prepare **đồng bộ** trên main thread khi bật nhạc (30–80 ms ở lần đầu). `SoundPool` cho tiếng click được khởi tạo lười ở lần điều hướng đầu tiên, nên tiếng click đầu tiên bị mất.

### P12 – Thiếu hạ tầng khởi động
Không dùng `androidx.core:core-splashscreen`, không có Baseline Profile, không có `profileinstaller`. Mã chạy ở chế độ JIT/interpreted trong những lần mở đầu, nên lần đầu vào mỗi màn hình chậm hơn 20–30 % so với khi đã có profile AOT.

### Điểm làm tốt (giữ nguyên)
- Truy vấn nặng của Dashboard, Reports, Budget đã chạy trên `Dispatchers.IO`. Reports còn dùng `async` song song.
- Có index `(user_id, date_ms)` và `(user_id, type, date_ms)` cho bảng giao dịch.
- Icon đều là vector XML, không có ảnh bitmap lớn trong `drawable/`.
- Release bật `minifyEnabled` và `shrinkResources`.
- `ListAdapter` + DiffUtil. ViewBinding (không dùng `findViewById` lặp).

---

## 4. Cảm quan người dùng (đóng vai người dùng thực tế)

> *Bối cảnh: tôi là nhân viên văn phòng, dùng Financier khoảng một năm, ghi 5–6 khoản chi mỗi ngày, máy Android tầm trung đời 2023.*

**Mở app.** Bấm icon xong tôi thấy màn hình trắng hoặc màu nền trơn khoảng một giây, rồi mới hiện màn đăng nhập có hoa anh đào. Chờ không lâu, nhưng app tài chính khác thường hiện logo ngay, còn ở đây tôi phải tự hỏi "nó có nhận lệnh chưa?".

**Đăng nhập.** Nhập mật khẩu xong phải đợi thêm khoảng 1–2 giây. Dashboard hiện ra với số dư **"0 ₫"** rồi mới nhảy sang số thật. Nhìn số 0 trên app quản lý tiền thì giật mình mất một nhịp.

**Chạm và cuộn.** Đây là điều khó chịu nhất mà khó gọi tên. Mọi nút đều có cảm giác **"dính"**: hiệu ứng gợn sóng hiện trễ một chút, và mỗi lần bắt đầu vuốt danh sách thì khựng ở đầu rồi mới trôi. Máy tôi màn 120 Hz nên cái khựng càng lộ, như app "nặng tay" dù giao diện nhìn khá nhẹ.

**Dashboard.** Lần đầu thấy cột biểu đồ mọc lên và danh sách giao dịch "rơi xuống" thì rất đẹp. Nhưng sau khi thêm một khoản chi hay mở màn khác rồi quay lại, **lần nào cũng diễn lại y hệt**, mất gần một giây trước khi tôi đọc được số. Đến ngày thứ ba thì hiệu ứng thành phiền.

**Chuyển tab.** Bấm sang tab Dịch vụ hơi khựng (màn đó rất nhiều thẻ). Quay về Trang chủ thì mọi thứ tải lại từ đầu, không giữ trạng thái cuộn.

**Tìm giao dịch.** Lúc mới dùng thì nhanh. Bây giờ có vài nghìn giao dịch, gõ "cafe" thì chữ hiện chậm hơn ngón tay, nhất là khi gõ nhanh.

**Profile.** Từ lúc đặt ảnh đại diện chụp bằng camera, mỗi lần mở Profile app **đứng hình nửa giây**, có lần còn tự thoát.

**Nhạc nền.** Ý tưởng dễ thương, nhưng lần bật đầu tiên có một cú khựng nhỏ.

**Tổng thể.** Giao diện đẹp, màu sắc dễ chịu, tính năng nhiều. Nhưng **cảm giác phản hồi chỉ khoảng 6/10**: app không bao giờ đơ hẳn, mà lúc nào cũng "chậm nửa nhịp". Với app tôi mở nhiều lần mỗi ngày chỉ để ghi một khoản chi 10 giây, độ trễ này cộng dồn thành lý do tôi cân nhắc dùng app khác.

| Tiêu chí cảm quan | Điểm (1–10) |
|---|---|
| Thẩm mỹ giao diện | 8 |
| Tốc độ mở app | 5 |
| Độ nhạy khi chạm / cuộn | 5 |
| Hiệu ứng chuyển cảnh (lần đầu → lần thứ 10) | 8 → 4 |
| Tìm kiếm khi dữ liệu lớn | 5 |
| Ổn định (Profile / ảnh đại diện) | 5 |
| **Tổng thể trải nghiệm hiệu suất** | **≈ 6** |

---

## 5. Kết luận

Giao diện Financier không chậm vì vẽ phức tạp mà vì **công việc bảo mật bị đặt sai chỗ**: kho phiên mã hóa bị mở lại liên tục trên main thread (P1, P3), và khóa DB vốn đã ngẫu nhiên vẫn bị "kéo dãn" bằng PBKDF2 tới hai lần, lần đầu trên main thread (P2). Hai nhóm này chiếm phần lớn độ trễ người dùng cảm nhận. Nhóm thứ hai là **làm lại việc không cần thiết** (P4, P5, P7): nạp lại toàn bộ dữ liệu, phát lại animation, bind lại toàn bộ danh sách. Các nhóm còn lại (layout, ảnh, âm thanh, profile AOT) tác động nhỏ hơn nhưng dễ sửa.

Đề xuất cải tiến và dự đoán hiệu suất: xem `report_ytuongtoiuu.md`.
