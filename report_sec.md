# Báo cáo đánh giá an toàn bảo mật Financier cho Android

**Ngày đánh giá:** 28/11/2026 · **Mã nguồn:** `d85017d`, nhánh `main`, cùng cấu hình trong thư mục làm việc · **Ứng dụng:** `com.financier.app`, phiên bản 1.0.0 (1), minSdk 30, targetSdk 34.

**Kết luận phát hành: rủi ro cao khi dùng với dữ liệu thật.** Việc cần làm trước tiên là bỏ yêu cầu nhập PIN thẻ và xử lý dữ liệu đã lưu. Hiện ứng dụng lưu cả số thẻ, hạn dùng và PIN vào cùng một cơ sở dữ liệu. Mã nguồn dùng SQLCipher với cách quản lý khóa khiến mọi bản cài cùng tên gói dùng chung bí mật mở cơ sở dữ liệu. APK đang có trong thư mục dự án còn cho phép gỡ lỗi. Tổ hợp này làm tăng hậu quả nếu bản sao dữ liệu riêng của ứng dụng bị lộ. Khuyến nghị chỉ dùng dữ liệu giả cho đến khi xử lý các mục chặn phát hành dưới đây.

## Phạm vi và mức độ chắc chắn

Đã rà soát tĩnh luồng đăng nhập, phiên, Room/SQLCipher, thẻ, hóa đơn, chuyển tiền nội bộ, SMS, Gemini, widget, ví theo dõi, WebView, định vị, xuất báo cáo, sao lưu và đóng gói. Đã kiểm tra trực tiếp metadata, hàm băm và chữ ký của APK có sẵn. Các luồng P2P và thanh toán hóa đơn được xem xét ghi bút toán trong Room trên cùng bản cài. Tác động tài chính mô tả bên dưới liên quan đến sổ theo dõi của người dùng. Trong các luồng này chưa thấy lệnh thanh toán tới ngân hàng.

| Đối tượng | Kết quả kiểm tra |
|---|---|
| `Financier.apk` tại thư mục gốc | SHA-256 `983c47cd14d53811eb190befbad0b74818f3910f69142d6b800d4024ec6e0ebb`. Có cùng SHA-256 với `app/build/outputs/apk/debug/app-debug.apk`. |
| Manifest và chữ ký trong APK | `aapt dump badging` báo `application-debuggable`. `apksigner verify --verbose --print-certs` xác nhận chữ ký v2 hợp lệ, chứng thư `CN=Android Debug`. |
| Khóa Gemini mặc định | Thuộc tính khóa trong cấu hình cục bộ và hằng tương ứng trong `BuildConfig.java` của debug đều không có giá trị khác rỗng. Người dùng vẫn có thể tự nhập khóa khi chạy. |
| Kiểm thử và giới hạn | Hai bài test trong mã nguồn kiểm tra phép cộng và tên gói. Đánh giá này chưa chạy ứng dụng trên thiết bị, chưa thử khôi phục bản sao, chưa kiểm toán dịch vụ bên ngoài và chưa quét CVE cho toàn bộ cây phụ thuộc. Báo cáo không xác nhận sự cố lộ dữ liệu đã xảy ra. |

Mức **Cao** áp dụng cho việc lộ bí mật nhạy cảm, vượt ranh giới tài khoản hoặc mất độ tin cậy của bản phân phối. Mức **Trung bình** áp dụng cho ảnh hưởng có phạm vi hẹp hơn hoặc cần thêm điều kiện về thiết bị, tính năng hay quyền truy cập. Trong các dẫn chiếu bên dưới, đường dẫn Kotlin bắt đầu từ `app/src/main/java/com/financier/app/`. Số sau tên tệp là dòng bắt đầu của đoạn liên quan.

## Các vấn đề cần xử lý trước khi phát hành

| Mã | Mức | Phát hiện và điều kiện ảnh hưởng | Hành động ưu tiên |
|---|---|---|---|
| SEC-01 | Cao | Người thêm thẻ phải cung cấp cả số thẻ, hạn dùng và PIN. Cả ba được lưu nguyên giá trị trong các cột của DB đã mã hóa. | Bỏ trường PIN, chỉ giữ biệt danh và bốn số cuối nếu đủ dùng. Di trú dữ liệu cũ. |
| SEC-02 | Cao | Khóa SQLCipher giống nhau giữa các bản cài. Người có bản sao DB và thông tin từ ứng dụng có thể đọc dữ liệu ngoài thiết bị. | Tạo khóa DB ngẫu nhiên theo bản cài, bảo vệ bằng Android Keystore và chuyển đổi DB hiện có. |
| SEC-03 | Cao | APK được kiểm tra bật gỡ lỗi, cấu hình release dùng khóa debug, công cụ LAN phục vụ APK debug qua HTTP. | Xây dựng, ký và kiểm tra một APK release riêng trước khi phân phối. |
| SEC-04 | Cao | Bản cài mới tự tạo quản trị viên bằng thông tin đăng nhập công khai. Quyền tạo hóa đơn phụ thuộc tên đăng nhập. | Tách dữ liệu demo khỏi release và kiểm tra quyền tại thao tác ghi. |
| SEC-05 | Cao | Người đã đăng nhập biết mã hóa đơn riêng của người khác có thể xem chi tiết và thay đổi trạng thái hóa đơn đó. | Ràng buộc đối tượng được phép ở cả truy vấn đọc lẫn thao tác thanh toán. |
| SEC-06 | Cao | Khi có khóa và gửi tin nhắn, cấu hình ghi log HTTP có thể đưa khóa Gemini và ngữ cảnh tài chính vào log thiết bị. | Bỏ ghi nội dung và bí mật ở tầng HTTP, kể cả khi API trả lỗi. |
| SEC-07 | Cao | Trên cùng thiết bị, quyền đọc SMS được cấp cho ứng dụng nhưng dữ liệu được gán cho hồ sơ đang đăng nhập. | Bắt buộc liên kết đúng hồ sơ, tài khoản và nguồn SMS trước khi nhập. |
| SEC-08 | Cao | Sau khi hết thời gian bất hoạt, màn hình đăng nhập mới có thể chấp nhận phiên cũ trước khi xác thực lại. | Giữ trạng thái khóa trong phiên cho đến khi xác thực thành công. |

### SEC-01 và SEC-02 · Dữ liệu thẻ và khóa cơ sở dữ liệu

`ui/profile/AddAccountDialog.kt:126–150` từ chối lưu nếu thiếu PIN. `ui/profile/ManageAccountsViewModel.kt:29–43` chuyển ba giá trị trực tiếp vào các cột ở `data/local/entity/FinancialAccountEntity.kt:49–56`. Luồng hiển thị danh sách ở `ui/profile/AccountAdapter.kt:27–32` chỉ cần tên, loại tài khoản và tiền tệ. Một bản sao DB bị đọc sẽ liên kết được thông tin nhận dạng thẻ với PIN nếu người dùng đã nhập thông tin thật.

`data/local/AppDatabase.kt:44–55,169–172` truyền vào SQLCipher một passphrase ghép từ tên gói và hằng số đóng gói bởi `app/build.gradle:29–32`. Đổi mật khẩu người dùng không thay đổi passphrase này. Điều kiện tiếp cận là có bản sao dữ liệu riêng, chẳng hạn qua môi trường debug đã được cấp quyền hoặc thiết bị bị xâm phạm. Việc cài một ứng dụng Android thông thường trên cùng thiết bị tự nó chưa cấp quyền đọc DB.

**Tiêu chí đóng.** Kiểm tra cả cài mới và nâng cấp từ DB phiên bản 5 bằng dữ liệu giả. Sau nâng cấp, giao dịch vẫn đủ, schema mới không chứa PIN, số thẻ chỉ còn phần cần hiển thị, DB mới không mở được bằng khóa cũ. Hai bản cài độc lập có khóa khác nhau. Khóa DB ngẫu nhiên có thể được bọc bằng khóa chính không xuất được trong Keystore. Đối với bản sao cũ đã phân phối, cần xác định phạm vi tồn lưu riêng. [Android Keystore](https://developer.android.com/privacy-and-security/keystore)

### SEC-03 · Bản phân phối cho phép gỡ lỗi

Bằng chứng trên APK nằm ở bảng phạm vi. `app/build.gradle:35–40` còn đặt `signingConfig signingConfigs.debug` cho release. Riêng cấu hình ký này không tự bật gỡ lỗi cho mọi bản release. `serve_apk.js:5–12,232` lắng nghe trên mọi giao diện mạng và chọn tệp APK debug. Khi dùng kênh này cho lần cài đầu, người nhận thiếu một nguồn độc lập để xác minh nhà phát hành. Khi thiết bị cho phép máy tính gỡ lỗi, bản debug cũng làm giảm mức bảo vệ dữ liệu của ứng dụng.

**Tiêu chí đóng.** Bản giao cho người dùng có chứng thư phát hành dự kiến, chữ ký hợp lệ, không bật `debuggable` và đến từ kênh phân phối xác thực. Kiểm tra các thuộc tính này trên chính tệp sẽ giao. Lập phương án chuyển người dùng thử sang bản chính thức do Android kiểm tra tính tương thích chữ ký khi cập nhật.

### SEC-04 · Quản trị viên dùng chung

`data/local/AppDatabase.kt:72–87,163` tạo tài khoản cố định trong DB rỗng và ghi thông tin đăng nhập vào log. `README.md:85–86` công bố thông tin này. `common/SessionManager.kt:125–128` quyết định quyền quản trị dựa vào tên tài khoản. `ui/services/CreateInvoiceBottomSheet.kt:52,117–135` dựa vào kiểm tra đó khi mở màn hình tạo hóa đơn. Người sử dụng được bản cài có thể đăng nhập vào hồ sơ mẫu và phát hành hóa đơn nội bộ cho hồ sơ khác. Mã được xem xét không chứng minh quyền đọc toàn bộ sổ giao dịch riêng của mọi hồ sơ.

**Tiêu chí đóng.** Release cài mới không tạo tài khoản dùng chung hoặc ghi mật khẩu ra log. Khi nâng cấp, thu hồi quyền mặc định của tài khoản demo mà vẫn bảo toàn sổ giao dịch. Kiểm tra vai trò của người dùng hiện tại ngay khi tạo hóa đơn.

### SEC-05 · Tra cứu hóa đơn thiếu kiểm tra chủ thể

Danh sách lọc theo người nhận, hóa đơn công khai hoặc người tạo ở `ui/services/BillsHubFragment.kt:121–137`. Đường tra cứu tại dòng 254–275 lại dùng `data/local/dao/InvoiceDao.kt:19–20`, chỉ lọc theo mã. Hóa đơn đã trả vẫn lộ tiêu đề và trạng thái. Với hóa đơn chưa trả, cùng luồng đi tới bước ghi `PAID` và `paidByUserId` tại `ui/services/BillsHubFragment.kt:331–360`. Khoản chi được ghi vào hồ sơ người thao tác, còn trạng thái thay đổi trên hóa đơn dành cho người khác.

**Tiêu chí đóng.** Kiểm thử bằng hai hồ sơ A, B và một hóa đơn chỉ định A. B không nhận được chi tiết và không làm đổi trạng thái hoặc phát sinh bút toán. Kiểm tra riêng quyền xem của người phát hành, quyền trả của người nhận và chính sách cho hóa đơn công khai. Dùng cùng điều kiện phân quyền khi ghi vào DB.

### SEC-06 · Khóa và nội dung tài chính trong log Gemini

`data/remote/RetrofitClient.kt:13–18` cài interceptor mức `BODY` không phân biệt biến thể build. `data/remote/GeminiApiService.kt:10–13` gắn khóa vào query của URL. `data/repository/AiRepository.kt:34–58,138–162` gửi lịch sử gần đây, câu hỏi, số dư, thu chi, nhóm chi và tổng hóa đơn. Người có quyền đọc log thiết bị hoặc nhận bản log chẩn đoán có thể thấy khóa và dữ liệu của yêu cầu. Rủi ro phát sinh ngay khi tạo yêu cầu, kể cả khi máy chủ từ chối khóa. Bản cấu hình đang xem có khóa mặc định rỗng.

**Tiêu chí đóng.** Kiểm tra log của bản release với dữ liệu giả ở các nhánh thành công, lỗi HTTP và lỗi mạng. Log không chứa URL kèm khóa, nội dung hội thoại hay số liệu. Nếu triển khai khóa do nhà phát hành quản lý, giữ bí mật phía dịch vụ có xác thực và hạn mức. Kiểm tra lịch sử chia sẻ log trước khi quyết định thu hồi khóa đã dùng. [Hướng dẫn quản lý khóa Gemini](https://ai.google.dev/gemini-api/docs/api-key)

### SEC-07 · SMS có thể vào sai hồ sơ và sai tài khoản

`receiver/SmsReceiver.kt:39–78` chọn người dùng đang đăng nhập và lấy tài khoản ngân hàng đầu tiên hoặc tài khoản đầu danh sách. `ui/profile/BankLinkFragment.kt:113–174` áp dụng cách chọn tương tự khi người dùng chủ động quét hộp thư của thiết bị. Cả hai luồng đều bỏ qua cờ liên kết được lưu từ `ui/profile/AddAccountDialog.kt:95–121`. Trên điện thoại có nhiều hồ sơ Financier, B có thể nhận thông tin giao dịch của A qua SMS mới hoặc lịch sử chưa nhập. Ngay cả khi chỉ có một hồ sơ, giao dịch của ngân hàng thứ hai vẫn có thể ghi vào tài khoản thứ nhất. Bảng log lưu nguyên văn SMS khớp, người gửi và thời điểm. Truy vấn chống trùng dùng nội dung và thời điểm trên toàn DB. Xem `data/local/dao/BankSmsLogDao.kt:8–12`.

**Tiêu chí đóng.** Lưu lựa chọn đồng bộ theo hồ sơ và tài khoản. Đưa tin chưa xác định được chủ sở hữu vào bước xác nhận, không tự gán cho tài khoản đầu tiên. Dùng định danh chống trùng tối thiểu, ràng buộc duy nhất và ghi bút toán cùng dấu đã nhập trong một transaction. Kiểm tra hai hồ sơ, hai ngân hàng, nhập đồng thời từ receiver và hộp thư, và trường hợp đã bỏ liên kết. Hộp thoại hiện tại đã giải thích quyền SMS và việc lưu nội dung trước khi xin quyền ở `ui/profile/BankLinkFragment.kt:86–95`.

### SEC-08 · Trạng thái khóa phiên sau thời gian bất hoạt

**Khóa do bất hoạt không được giữ đến khi xác thực xong.** `MainActivity.kt:146–157` ghi mốc thời gian ngay lúc hết hạn rồi yêu cầu đăng nhập qua Intent. `common/SessionManager.kt:68–84` chỉ coi phiên hết hạn sau ba phút tính từ mốc vừa ghi. Một lần khởi tạo màn hình đăng nhập khác trong khoảng này có thể coi phiên là hợp lệ, xóa mốc và vào màn hình chính theo `ui/auth/LoginActivity.kt:50–79`. Ảnh hưởng khi có người cầm thiết bị đang mở khóa sau thời gian bất hoạt.

**Tiêu chí đóng.** Lưu cờ bắt buộc xác thực trước khi chuyển màn hình. Chỉ xóa cờ sau xác thực thành công. Kiểm tra việc tạo lại Activity, mở từ launcher và widget khi đang ở màn hình khóa.

## Các phát hiện bổ sung

| Mã · Mức | Bằng chứng và ảnh hưởng | Khắc phục và tiêu chí kiểm tra |
|---|---|---|
| SEC-09 · Trung bình | **Mật khẩu dễ bị dò nếu lộ DB.** `common/SecurityUtils.kt:7–20` dùng một lần SHA-256 cùng salt cố định. Hai người có cùng mật khẩu sẽ có cùng hash. `ui/auth/RegisterDialog.kt:54–60` chấp nhận sáu ký tự. Luồng đăng nhập ở `ui/auth/LoginActivity.kt:221–261` không tích lũy số lần thử sai. | Dùng hàm dẫn xuất dành cho mật khẩu với salt ngẫu nhiên từng người và chi phí phù hợp thiết bị. Nâng cấp hash khi lần đăng nhập hợp lệ tiếp theo xảy ra. Giới hạn tốc độ thử trên giao diện. Kiểm tra hai người dùng cùng mật khẩu có hash khác nhau. |
| SEC-10 · Trung bình | **Phiên và khóa cá nhân có thể bị ghi rõ hoặc dùng chéo.** Khi khởi tạo kho mã hóa gặp lỗi, `common/SessionManager.kt:25–39` chuyển sang preferences thường cho các lần đọc/ghi tiếp theo. Ngoài ra, khóa Gemini dùng một mục chung cho phiên. Luồng tái xác thực có thể đăng nhập hồ sơ khác ở `ui/auth/LoginActivity.kt:234–254` và `saveSession` không xóa khóa cũ (`common/SessionManager.kt:42–65,133–149`). Hộp cấu hình còn điền lại toàn bộ khóa ở `ui/ai/AiChatFragment.kt:104–129`. Đăng xuất tường minh có xóa phiên. | Khi kho bí mật lỗi, khóa phiên và yêu cầu thiết lập lại an toàn. Ràng buộc khóa với đúng chủ sở hữu và che giá trị trên UI. Kiểm tra đổi hồ sơ ngay tại bước tái xác thực và lỗi Keystore bằng dữ liệu giả. |
| SEC-11 · Trung bình | **Sổ thanh toán có thể ghi một phần, ghi trùng hoặc sai tiền tệ.** P2P kiểm tra số dư đã tải trước, sau đó ghi bên gửi và bên nhận qua hai lần insert, dùng cùng con số dù tài khoản nhận có thể khác tiền tệ (`ui/services/P2PTransferBottomSheet.kt:84–102,218–226,309–350`). Thanh toán hóa đơn cũng ghi khoản chi, trạng thái và khoản thu riêng, thiếu điều kiện chuyển trạng thái một lần và kiểm tra số dư tại lúc ghi (`ui/services/BillsHubFragment.kt:291–315,331–377`). Xóa một bút toán từ lịch sử cũng chỉ xóa một phía (`ui/transactions/TransactionsFragment.kt:47–54`, `TransactionsViewModel.kt:82–85` trong cùng thư mục). | Dùng một transaction Room cho mỗi nghiệp vụ, định danh duy nhất cho lệnh, kiểm tra số dư và quyền bên trong transaction. Quy định rõ chuyển đổi tiền tệ hoặc giới hạn cùng tiền tệ. Liên kết các bút toán và dùng nghiệp vụ đảo thay cho xóa một phía. Kiểm tra lỗi giữa hai bước ghi, gửi lại cùng lệnh và cặp VND/USD. |
| SEC-12 · Trung bình | **WebView tin tức nhận URL và nhãn nguồn từ ngoài.** Launcher được export ở `app/src/main/AndroidManifest.xml:57–66`. `ui/auth/LoginActivity.kt:300–305` chuyển toàn bộ extras sang Main sau khi qua cổng phiên. `MainActivity.kt:110–127` dùng dữ liệu đó để mở bài. `ui/news/ArticleReaderActivity.kt:39–47,74–87,101–109` tải URL đầu vào, bật JavaScript và cho điều hướng tới host tùy ý. Nội dung bên ngoài có thể mang nhãn nguồn tùy chọn trong giao diện Financier, gây nhầm lẫn hoặc lừa nhập thông tin. | Chỉ chuyển các tham số cho phép. Kiểm tra scheme HTTPS và hostname chính xác trước lần tải đầu và mỗi lần điều hướng. Lấy nhãn nhà xuất bản từ cấu hình tin cậy. Kiểm tra URL ngoài danh sách và chuyển hướng khác miền. [Android về kiểm tra URI trong WebView](https://developer.android.com/privacy-and-security/risks/unsafe-uri-loading) |
| SEC-13 · Trung bình | **Quy tắc chuyển thiết bị và nâng cấp DB chưa bảo vệ dữ liệu nhất quán.** Android 11 loại cả thư mục DB và preferences phiên. Từ Android 12, XML chỉ khai báo `cloud-backup` với hai tên tệp, thiếu `device-transfer` (`app/src/main/AndroidManifest.xml:16–19`, `app/src/main/res/xml/backup_rules.xml:2–5`, `data_extraction_rules.xml:2–7` cùng thư mục). Chuyển thiết bị có thể mang theo dữ liệu ngoài dự kiến. Mặt khác, `data/local/AppDatabase.kt:49–56` cho phép Room xóa và tạo lại DB khi thiếu migration. | Khai báo riêng dữ liệu được phép sao lưu và chuyển thiết bị, rà soát cả tệp phụ DB. Triển khai migration bảo toàn sổ và xử lý bí mật cũ. Kiểm tra sao lưu, phục hồi và nâng cấp trên API 30 và 31+ với bản ghi giả. [Quy tắc sao lưu Android](https://developer.android.com/identity/data/autobackup) |
| SEC-14 · Trung bình | **Chọn chế độ AI cục bộ có thể vẫn gửi dữ liệu.** `ui/ai/AiChatFragment.kt:152–166` xóa khóa cá nhân và thông báo đã bật On-Device. `common/SessionManager.kt:146–153` quay về khóa đóng gói nếu có. Khi đó, tin nhắn tiếp theo gửi cả tóm tắt tài chính và tối đa 40 mục hội thoại gần đây (`data/repository/AiRepository.kt:34–58,124–146`). Điều kiện là bản build có khóa mặc định. Ngoài ra, bí mật đóng gói qua `app/build.gradle:21–29` có thể bị trích xuất từ ứng dụng được giao. | Lưu lựa chọn cục bộ/đám mây độc lập với sự hiện diện của khóa. Chỉ gửi khi người dùng chọn cloud và biết những trường sẽ gửi. Kiểm tra chọn On-Device tạo **0 yêu cầu mạng Gemini** kể cả khi tồn tại khóa, và hội thoại đã trao đổi ở chế độ cục bộ không tự chuyển lên cloud. |
| SEC-15 · Trung bình | **Thông tin có thể còn hiển thị ngoài phiên.** Widget hiển thị tên/ghi chú và số tiền hóa đơn khi `isLoggedIn` còn đúng, bỏ qua trạng thái yêu cầu xác thực (`widget/FinanceWidgetProvider.kt:60–75,106–139,161–166`). Đăng xuất ở `ui/profile/ProfileFragment.kt:86–92` không làm mới widget ngay. Ví theo dõi lại lưu địa chỉ và hợp đồng token vào preferences dùng chung, tự hiển thị và truy vấn khi hồ sơ tiếp theo mở màn hình (`ui/crypto/CryptoWalletFragment.kt:20–50`). Địa chỉ là công khai trên chuỗi, nhưng việc gắn địa chỉ với một cá nhân là thông tin riêng. | Ẩn chi tiết widget khi khóa, cập nhật ngay lúc đăng xuất và cho người dùng chọn mức hiển thị. Lưu danh sách ví theo hồ sơ. Kiểm tra cả giao diện lẫn truy vấn mạng sau khi chuyển từ A sang B. |
| SEC-16 · Trung bình | **Tìm ATM gửi vị trí và có thể chỉ đường tới địa điểm tự sinh.** `ui/nearby/NearbyPlacesRepository.kt:20–63,115–169` gửi tọa độ với sáu chữ số thập phân tới các máy chủ Overpass theo thứ tự thử lại. Khi không có kết quả, ứng dụng tạo tọa độ từ khoảng lệch cố định quanh người dùng rồi gắn tên ngân hàng. `ui/nearby/NearbyPlacesFragment.kt:173–196,214–226` hiển thị kết quả và cung cấp chỉ đường. Người dùng có thể đi tới địa điểm chưa được xác minh, trong khi nhiều nhà cung cấp có thể đã nhận tọa độ khi các lần gọi trước lỗi. | Giảm độ chính xác gửi đi theo nhu cầu tìm kiếm, giải thích bên nhận và ưu tiên vị trí gần đúng. Khi mất nguồn dữ liệu, hiển thị trạng thái thiếu kết quả hoặc dùng dữ liệu đã xác minh có thời điểm cập nhật. Kiểm tra khi tất cả nguồn đều lỗi. |

## Thứ tự khắc phục và nghiệm thu

1. **Trước khi thu thập dữ liệu thật:** bỏ thu PIN và số thẻ đầy đủ, rà soát bản cũ đã phát, di trú dữ liệu và thay khóa DB. Kiểm tra APK phát hành cuối cùng trên cả chữ ký và cờ gỡ lỗi.
2. **Trước khi cho nhiều hồ sơ sử dụng chung:** loại quản trị viên mặc định, sửa quyền hóa đơn, ràng buộc SMS với tài khoản, duy trì khóa phiên và tách bí mật theo người dùng. Dùng hai hồ sơ có dữ liệu khác nhau để xác nhận mọi đường đọc, ghi và hiển thị liên quan.
3. **Trước khi bật AI và sử dụng sổ để đối chiếu:** tắt log nhạy cảm, chứng minh chế độ cục bộ không phát sinh yêu cầu Gemini, kiểm tra tính nguyên tử và tiền tệ của bút toán. Hoàn thành kiểm thử WebView, widget, sao lưu/phục hồi và định vị trên bản ứng viên phát hành.

Các kiểm soát nên duy trì gồm truy vấn Room dùng tham số, quyền hệ thống `BROADCAST_SMS` bảo vệ receiver (`app/src/main/AndroidManifest.xml:27–35`), xác nhận bổ sung trong luồng P2P (`ui/services/P2PTransferBottomSheet.kt:229–295`) và xuất PDF/CSV qua trình chọn tài liệu của Android do người dùng khởi tạo (`ui/reports/ReportsFragment.kt:33–35,68–77,117–120`).
