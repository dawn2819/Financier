# Đánh giá và lộ trình Financier

## Hiện trạng đã hoàn thành

Financier là ứng dụng Android Kotlin (UI chủ đề hoa anh đào Sakura Light/Dark, kiến trúc MVVM + Repository + Room/SQLCipher offline-first) gồm các màn hình Dashboard, Giao dịch, Ngân sách, Báo cáo, Tài khoản, Hóa đơn/P2P, Ví Crypto chỉ đọc, Bản tin, Trò chơi giải trí nội bộ và Trợ lý AI Gemini BYOK.

### Nền tảng bảo mật, dữ liệu & hiệu suất đã xác thực
- **Môi trường build & kiểm thử:** Đã chuẩn hóa JDK 21 + Android SDK 34; vượt qua bộ kiểm thử Unit Debug/Release (`P0`–`P5`, migration schema, `SessionCacheTest`) và `lintRelease` (0 lỗi).
- **Schema v10 & migration tường minh:** Đã bỏ `fallbackToDestructiveMigration()`, xuất schema từ `5.json` → `10.json`, thêm migration `5→6→7→8→9→10`, loại bỏ trường nhạy cảm `cardPin` (chỉ giữ `card_last4`), khóa `currency` trên `BudgetEntity` theo tiền tệ lúc tạo, gắn metadata `link_type`/`link_id` chống sửa/xóa giao dịch P2P & hóa đơn, và soft-archive tài khoản đã phát sinh giao dịch/P2P.
- **Mã hóa & khóa phiên:** SQLCipher dùng khóa 256-bit bọc bằng Android Keystore (`DatabaseKeyManager`, `DatabaseRekeyCoordinator`) kết hợp luồng khôi phục qua bản sao lưu `.fnbak` AEAD khi Keystore hỏng; phiên đăng nhập dùng RAM `SessionCache` + `EncryptedSharedPreferences` (fail-closed, timeout đơn điệu 3 phút, PIN/PBKDF2-HMAC-SHA256 & `BIOMETRIC_STRONG`).
- **Tối ưu hiệu suất màn hình:** Khởi tạo DB bất đồng bộ khỏi Main thread, gộp mở SQLCipher một lượt khi trạng thái đã xác thực, SQL grouped balance sum, `AvatarBitmapCache` (`LruCache`, `inSampleSize`, `RGB_565`), nén nhạc nền `.ogg` + `prepareAsync()`, bỏ khóa tần số quét 120Hz cố định, làm phẳng layout (`ServicesHub`, `Dashboard`, `Profile`, `item_transaction`) + `ViewStub`, khử Overdraw lớp nền Window/Activity, cờ animation theo phiên trên ViewModel, loại bỏ hoàn toàn `notifyDataSetChanged()` sang `ListAdapter`/`DiffUtil`, `Paging 3` + SQL filtering cho lịch sử giao dịch, `SplashScreen` + `BaselineProfile`, cùng hạ tầng đo `:macrobenchmark` / `ScreenPerfTracker` (`JankStats`) / `./scripts/measure_demo_perf.sh` & `./scripts/audit_perf_static.py`.

### Giới hạn hiện có (chủ đích thiết kế)
- Tỷ giá `USD`/`VND` hiện dùng hằng số quy đổi cố định (`25,000`) trong `MoneyValidator` cho ứng dụng offline-first.
- Các tính năng giải trí trong `EntertainmentHubFragment` / `ServicesHubFragment` giữ tính chất mô phỏng cục bộ tách biệt hoàn toàn khỏi sổ cái tài chính thật.
- Đọc SMS ngân hàng lọc người gửi theo ranh giới ký tự (`VCB`, `Techcombank`, `MB Bank`, `ACB`, `VPBank`, `BIDV`, `Agribank`, `VietinBank`, `TPBank`, `Sacombank`), bắt buộc chọn tài khoản ngân hàng liên kết hợp lệ và lưu hash `sha256:` để chống trùng không giữ nguyên văn SMS nhạy cảm.

## Lộ trình tiếp theo (nếu mở rộng tính năng)

1. **Giao dịch định kỳ & nhắc hóa đơn:** Thêm lịch lặp theo chu kỳ và thông báo trước hạn.
2. **Mục tiêu tiết kiệm:** Theo dõi số dư mục tiêu, tiến độ và đóng góp theo từng tài khoản.
3. **Tỷ giá linh hoạt:** Lưu mốc thời gian tỷ giá và cho phép cập nhật thủ công hoặc đồng bộ có xác nhận người dùng.
4. **Đo hiệu suất thực tế (Macrobenchmark):** Bổ sung bài đo Startup/FrameTiming trên thiết bị Android thật với 2.000–10.000 giao dịch mẫu.
