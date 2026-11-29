# Kế hoạch phát triển bảo mật Financier

**Hiệu chỉnh ngày 29/11/2026 · Android local-first · mã nguồn `d85017d`.** Kế hoạch giữ sổ tài chính trên máy. Chức năng cloud dùng khóa Gemini do từng người dùng cung cấp (BYOK). Các nghiệp vụ P2P, hóa đơn và thưởng hiện tác động tới sổ cục bộ. Căn cứ lập kế hoạch gồm [báo cáo bảo mật](report_sec.md), [phản hồi kỹ thuật](report_agentForSec.md) và [bảng đối chiếu đã hiệu chỉnh](report_y_tuong.md). Đặc tả xử lý nằm ở [logic_s3c.md](logic_s3c.md).

## Năm quyết định cho bản Android

| Chủ đề | Phương án đề xuất |
|---|---|
| AI và tín hiệu thiết bị | Giữ On-Device + Gemini BYOK qua HTTPS. Hạn mức theo bản cài và hồ sơ. Hoãn gateway, quota server, SPKI pinning và Play Integrity đến khi có backend và quy trình vận hành. Root/Developer Options chỉ là tín hiệu tư vấn cục bộ. |
| S04 · AES-GCM riêng cho amount/note | Hoãn. Khóa SQLCipher ngẫu nhiên được Keystore bảo vệ, quyền DAO theo hồ sơ và SUM/LIKE hiện tại đáp ứng mục tiêu của bản này. S04 vẫn mở để xét lại khi có ranh giới khóa khác. Bản sao di động vẫn dùng AEAD. |
| Hóa đơn doanh nghiệp | Đề xuất chỉ cho tạo hóa đơn demo ở debug. Release đóng cả điểm vào và lệnh ghi tạo mới, thu hồi đặc quyền demo cũ. Người dùng còn truy cập lịch sử và hóa đơn đúng phạm vi. Tính năng phát hành thật sẽ cần định nghĩa bên cấp quyền. |
| Mật khẩu và PIN | Mật khẩu hồ sơ dùng cho đăng nhập đầu tiên, đổi hồ sơ, đặt lại PIN và phương án dự phòng của P2P. PIN ứng dụng sáu số là tùy chọn mở lại hồ sơ gần nhất. Sinh trắc mạnh gắn với CryptoObject, đăng ký riêng theo hồ sơ. PBKDF2 chạy ngoài UI, chi phí quyết định sau đo. |
| Bắt đầu triển khai | Dự kiến đưa wrapper về 8.13 rồi thực hiện P0. Đây là đề xuất cho đợt sửa mã. Lần thẩm định này chỉ cập nhật tài liệu và chạy kiểm tra build. |

## Bước chuẩn bị · Xác lập build có thể lặp lại

Ngày 29/11, chạy trên JDK 21 với cùng mã ứng dụng và AGP 8.13.2. Wrapper trong Git HEAD là 8.13, thay đổi đang staged chọn 9.7.1.

| Cách chạy | Kết quả quan sát |
|---|---|
| `.\gradlew.bat testDebugUnitTest --offline` qua wrapper 9.7.1 | Dừng tại `app/build.gradle:2` khi áp dụng plugin Android. Thông báo chỉ ra `InternalProblems` đã bị gỡ trong Gradle 9.6.0. |
| Gọi trực tiếp Gradle 8.13 đã cài, cùng task và `--offline` trước khi nạp JUnit | Đã qua cấu hình và biên dịch mã debug. Test dừng do cache thiếu `junit:junit:4.13.2`. |
| Gọi trực tiếp Gradle 8.13 với `testDebugUnitTest`, cho phép tải dependency | `BUILD SUCCESSFUL`. Test hiện tại kiểm tra phép cộng. Đây là baseline build, chưa có bằng chứng cho các kiểm soát bảo mật dự kiến. |

Sau khi nạp dependency, lần gọi trực tiếp 8.13 với cùng task và `--offline` cũng thành công. XML kết quả ghi 1 test, 0 lỗi.

Khi bắt đầu sửa mã, đồng bộ wrapper 8.13, chạy lại test bằng wrapper, kiểm tra APK debug và lưu kết quả CI. Giữ AGP/Kotlin đang hoạt động để giới hạn phạm vi. Version catalog chứa phiên bản Kotlin/Compose khác nhưng app hiện dùng XML và plugin từ build.gradle. [Bảng tương thích AGP 8.13](https://developer.android.com/build/releases/agp-8-13-0-release-notes)

## Lộ trình và tiêu chí nghiệm thu

| Mốc | Công việc và phạm vi | Bằng chứng để kết thúc |
|---|---|---|
| **P0 · Giảm phơi lộ ngay** | Sau baseline: bỏ thu PIN/số thẻ đầy đủ, thêm migration **v5 → v6** loại dữ liệu cũ, lưu tối đa bốn số cuối, bật exportSchema và bỏ destructive fallback. Sửa cả cloud backup và device-transfer. Tắt log HTTP nhạy cảm, bỏ khóa Gemini mặc định release. Chuyển seed và phát hành hóa đơn mẫu sang debug, bỏ mọi fallback dawn. Dùng khóa ký release ngoài Git. Chặn thưởng game ghi INCOME vào sổ phát hành. | Cài mới và nâng từ v5 giữ nguyên sổ, không còn PIN/số thẻ đầy đủ trong schema đích. Phiên/DB/tệp phụ nằm ngoài backup tự động. Đăng ký tên dawn không có đặc quyền, mở trực tiếp màn hình tạo cũng không ghi được. Soát APK gốc, server LAN và cả `.apk-download/`. |
| **P1 · Phiên, quyền và giao diện ngoài** | Một trạng thái khóa cho launcher, widget, Intent và thao tác ghi. FLAG_SECURE. Bỏ tìm tài khoản dự phòng bằng userId khi nhập tên sai và bỏ preferences bản rõ khi Keystore lỗi. Nâng hash, PIN riêng, lockout bền vững, sinh trắc mạnh cho mở khóa và P2P. Tách khóa BYOK, ví theo dõi, điểm danh theo hồ sơ. Phân quyền xem/trả hóa đơn. Vá WebView và Nearby ngay trong mốc này. | Hai hồ sơ A/B có dữ liệu khác nhau. Hết ba phút, đổi hồ sơ, logout, mở từ widget hoặc khôi phục Activity giữ đúng quyền. Kiểm tra thiết bị Class 2, hủy sinh trắc và đổi khóa. WebView chỉ tải nguồn hợp lệ, không phát lại extras cũ. Khi hết nguồn ATM, không chỉ đường tới tọa độ tạo mẫu. |
| **P2 · Khóa DB và sổ cái** | Bọc khóa SQLCipher ngẫu nhiên trong Keystore, tách đợt đổi khóa khỏi migration v6. Đảm bảo đường nâng thẳng từ v5. Ghi P2P/hóa đơn nguyên tử với Room, đúng tiền tệ và chống lặp. Kiểm tra `isFinite()`, miền và scale tại mọi cửa ghi. Cải thiện SMS và thưởng điểm mô phỏng. Giữ kiểu lưu hiện tại đến khi migration tiền tệ riêng được nghiệm thu. | Sai khóa/gián đoạn không tạo DB trắng. So số dòng và tổng theo hồ sơ, tài khoản, tiền tệ. Gửi lại P2P chỉ có một cặp bút toán. Bộ dữ liệu thử có NaN, vô cực, phần lẻ, mẫu SMS có dấu phân nhóm, thiếu quyền thông báo, trùng receiver/inbox, hai tài khoản cùng ngân hàng. Thưởng không đổi số dư thật trong ứng dụng. |
| **P3 · Chức năng và khôi phục** | Bổ sung lịch, lọc danh mục chính xác, chọn tài khoản nguồn khi ghi tay. Danh mục động thay nút cố định cho cả thu và chi. Thống nhất kỳ báo cáo, cảnh báo ngân sách được ghi một lần. Backup/restore AEAD theo hồ sơ qua trình chọn tệp, giữ PDF/CSV đọc được ở đích do người dùng chọn. | Lịch, danh sách và báo cáo khớp sát ranh ngày/tháng. Đổi tên/lưu trữ danh mục giữ lịch sử. Khôi phục sang máy mới bằng tệp và bí mật riêng, tệp lỗi không làm đổi sổ đích. |
| **P4 · AI an toàn trong app** | Công tắc local/cloud riêng, BYOK theo hồ sơ, `x-goog-api-key`, không log header/body. Kiểm tra model khả dụng thay cho endpoint 1.5 hardcode. Một yêu cầu đang chạy, thời gian chờ và giới hạn cục bộ. Giảm dữ liệu gửi, lọc hai chiều. Chỉ hỗ trợ đề xuất thêm giao dịch tay và đổi ngân sách, duyệt native một lần. | Local gửi **0** yêu cầu Gemini dù đã có key. Với dịch vụ thử: kiểm tra 401/403/404/429, lỗi TLS, gửi từ bàn phím và nút bấm, đổi hồ sơ giữa chừng. Hủy hoặc hết hạn tạo 0 bản ghi; xác nhận lặp chỉ ghi một lần. |
| **P5 · Kiểm chứng release** | Rà dependency, chứng thư, R8, Android API 30/31+ và luồng SMS/notification trên API 33+. Cảnh báo môi trường root/Developer Options ở mức tư vấn. Kiểm tra lại WebView, Nearby, backup, mở khóa, BYOK và migration trên APK release thực. | Lưu SHA-256, dấu vân tay chứng thư, cờ debug và kết quả test trên chính APK giao. Không có khóa dịch vụ hay log bí mật. Lỗi Cao được xác minh đã đóng trước khi phát dữ liệu thật. |

## Truy vết

| Mốc | Yêu cầu | Phát hiện gốc và bổ sung |
|---|---|---|
| P0 | S05, S11, S14 | SEC-01, SEC-03, SEC-04, SEC-06, SEC-13. Kiểm tra cả bốn fallback dawn và thu hồi quyền demo đã có trên máy. |
| P1 | F09, S01, S02, S09, S10, S12 | SEC-05, SEC-08, SEC-09, SEC-10, SEC-12, SEC-15, SEC-16. Kiểm tra login tên sai, khóa Gemini sau logout, extras cũ và prefs dùng chung. |
| P2 | F01, F03, S03, S04 (hoãn), S12 | SEC-02, SEC-07, SEC-11, SEC-13. Kiểm tra vòng đời SMS, tiền thập phân và số dư từ thưởng trò chơi. |
| P3 | F01, F02, F03, F04, F05, F07, F08, F09, S11 | SEC-11, SEC-13. So sổ trước/sau đổi danh mục và sau phục hồi. |
| P4 | F06, S05, S06 (TLS; pinning hoãn), S07, S08 | SEC-06, SEC-10, SEC-14. Quota phía Google gắn với dự án sở hữu BYOK. |
| P5 | F08, F09, S10, S12, S13, S14 | SEC-03, SEC-12, SEC-15, SEC-16. Kiểm chứng tích hợp, phát hành và phân phối. |

**Điều kiện triển khai dữ liệu cũ.** Thiết bị đang dùng bản ký debug có thể không cập nhật trực tiếp được sang chứng thư phát hành khác. Trước khi hướng dẫn thay bản cài, cần chứng minh cách xuất an toàn từ bản cũ và nhập lại được trên máy thử. Khi lỗi di trú, giữ nguồn DB mã hóa và mốc phục hồi. Nếu chọn chuyển Double sang Long, lập migration riêng cho số dư đầu, giao dịch, ngân sách và hóa đơn, có quy tắc làm tròn đã duyệt. Thời lượng từng mốc phụ thuộc số liệu và benchmark thực tế.
