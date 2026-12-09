# Sẵn sàng phát hành

## Build nội bộ

Từ `wearos-app`, chạy `./gradlew testDebugUnitTest assembleDebug assembleRelease bundleRelease`. Trên Windows dùng `./gradlew.bat`. Bản nội bộ dùng phiên bản `1.1.0-dev`, `versionCode=2`; `applicationId=com.wearos.ancsbridge` giữ đường cập nhật và dữ liệu trên watch. Nếu phát hành lẫn upstream với ID riêng, cần kế hoạch cài đặt và ghép lại vì Android coi hai ID là hai ứng dụng.

`app-release.aab` và `app-release-unsigned.apk` là build nội bộ chưa ký. Release candidate cần nghiệm thu T01–T28, khóa ký phát hành được chủ dự án cấu hình và kiểm tra lại Play Data safety. APK debug dùng để cài kiểm thử trên watch.

## Dữ liệu và quyền

- Nhật ký chẩn đoán mặc định chỉ ghi trạng thái, bộ đếm, kết quả probe và latency. Người dùng chủ động xuất tệp vào thư mục riêng của app trên watch. WearBridge mặc định giữ history tắt. Khi bật, lịch sử phiên ghi tên app và thời gian trên watch, tự xóa khi ngắt phiên hoặc tắt history.
- Quyền Nearby devices phục vụ kết nối và quảng bá khi ghép. Quyền scan runtime dùng cho bản legacy. Thông báo cần quyền Android. Quyền mô tả cuộc gọi và CDM association chỉ dùng trong màn hình thử nghiệm. Bản mặc định dùng API Bluetooth/Telecom công khai. Foreground service có loại `connectedDevice`.
- `allowBackup=false` và `dataExtractionRules` loại cấu hình peer và dữ liệu riêng khỏi backup/transfer. Kiểm tra restore trên thiết bị Samsung nằm trong nghiệm thu. [Android Auto Backup](https://developer.android.com/identity/data/autobackup)
- Nội dung notification và SMS hiển thị trên watch theo quyền đã cấp. Không có server, analytics hay quyền Internet trong thiết kế Wear OS. Tôn trọng DND và quyền full-screen của hệ thống. Kiểm tra privacy trên iPhone/watch khóa theo T13.
- Manifest release hợp nhất có `ACCESS_NETWORK_STATE` từ dependency. Kiểm tra APK xác nhận quyền `INTERNET` và receiver fixture debug vắng mặt.

## Phụ thuộc và ghi công

- Giữ giấy phép MIT và copyright gốc trong [LICENSE](../../LICENSE), đồng thời đóng gói bản sao trong APK và AAB. Đã kiểm tra cây `releaseRuntimeClasspath` và POM của Wear Compose Material3 1.5.6, Media3 1.5.1, Coroutines 1.11.0 và Guava 33.3.1-android. Các gói đại diện này khai báo Apache 2.0, trong đó Guava kế thừa từ POM cha. Kiểm tra toàn bộ notice đóng gói trước phân phối.
- Icon ứng dụng dùng Android drawable trong repo. Các icon Lucide hiện có mang ISC theo chú thích asset. Trước phân phối, đối chiếu nguồn của toàn bộ icon thương hiệu và thông báo bản quyền đi kèm. [Lucide license](https://lucide.dev/license)

## Điều kiện nghiệm thu

Ghi T01–T28 trên đúng bộ thiết bị. Đo reconnect, 24h/72h soak và pin A/B theo cùng workload, AOD và điều kiện mạng. Chỉ đổi capability sang `VERIFIED` hoặc `BLOCKED` theo bằng chứng thiết bị. [Ma trận nghiệm thu](TEST-MATRIX.md) · [Gate companion](IOS-COMPANION-DECISION.md)
