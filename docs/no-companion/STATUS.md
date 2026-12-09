# Trạng thái No-Companion

- Baseline và HEAD lúc bắt đầu `3fad21797d3fc85dbd8128cca659832f66757a4e`. So sánh phần thay đổi của fork với parent `9bd413b`. Working tree ban đầu sạch.
- Cập nhật 2026-12-09 cho bản nội bộ `1.1.0-dev`.

## Milestone

| Mốc | Tình trạng | Phần đã triển khai |
|---|---|---|
| M0 | Đã thực hiện trên Windows và Wear OS emulator | Kiểm kê baseline, mode mặc định độc lập, build legacy tùy chọn, kiểm thử replay ANCS và log metadata đã bỏ định danh trực tiếp. |
| M1 | Implemented / Pending device test | Luồng N0/N1, cửa sổ ghép 120 giây, xác nhận và hủy trên watch, reconnect đúng peer với backoff, Pause/Forget, Classic selection riêng. Serialize GATT read/write/CCCD của ANCS và AMS trên cùng link và ngừng retry tự động khi CCCD báo lỗi quyền. |
| M2 | Implemented / Pending device test | Ưu tiên cuộc gọi trong queue, coalesce theo UID, đếm drop và đo latency. Get App Attributes phân mảnh, cache theo phiên, catalog, app/category rules và ẩn preview. Action theo phiên. Đã replay burst 20, metadata, cập nhật/xóa và reconnect trên emulator. T11–T15 và T20 vẫn chờ iPhone. |
| M3 | Probe sẵn sàng / Pending device test | SDP, association do người dùng xác nhận và quan sát Telecom đã che danh tính. Giữ action ANCS và system UI. T16–T19 phải xác minh HFP route và account identity trước khi xây coordinator, mở điều khiển trên watch hoặc thử outgoing/DTMF. |
| M4 | Implemented / Pending device test | AMS command gating, đọc metadata đầy đủ khi bị cắt, tùy chọn nguồn iPhone. PBAP mẫu consented qua secure OBEX, parser vCard và kiểm thử tra số. Caller lookup thực tế và cache chờ T21, AMS chờ T25. |
| M5 | Implemented / Pending device test | MAP listing, đọc nội dung và gửi SMS gắn peer. Cập nhật trạng thái accepted/rejected/not sent/unconfirmed và hủy khi đổi peer. SMS giao thực tế, MMS/iMessage/RCS/MNS chờ T22–T24. |
| M6 | Polish triển khai / Pending device test | Lịch sử metadata phiên opt-in, haptics, privacy, export chẩn đoán, giao diện cài đặt tiếng Việt/Anh và backup rules. Có kết luận nghiên cứu ban đầu cho từng P2. T26–T28 vẫn chờ phần cứng. |
| M7 | Build nội bộ sẵn sàng / Gate chưa mở | Bản `1.1.0-dev`, versionCode 2, APK debug và build release unsigned. Có hồ sơ release và đề xuất companion tạm thời `DEFER`. Cần nghiệm thu thiết bị và cấu hình khóa ký phát hành trước RC. |

## Build và test

| Kiểm tra | Baseline | Thay đổi hiện tại |
|---|---|---|
| Wear OS JVM unit tests | PASS, 57 test chạy lại bằng `:app:testDebugUnitTest --rerun` | PASS, 73 test cho bản mặc định và legacy. |
| Debug APK | PASS, task up-to-date | PASS, build mặc định và build legacy. |
| Release APK minified, lintVitalRelease và AAB | PASS với APK | PASS cho build unsigned. Manifest release loại receiver replay và quyền Internet. |
| ANCS fixture replay trên Wear OS emulator API 36 | PASS | PASS với bản mặc định và legacy. Các kịch bản gồm metadata phân mảnh, burst 20 và incoming/Removed. Bản mặc định còn kiểm tra ẩn preview, xuất diagnostics, Pause qua mở lại ứng dụng và Forget. |
| Kiểm tra firmware mục tiêu | NOT_RUN | NOT_RUN. Người dùng đã chọn tiếp tục kiểm tra tự động trong lượt này. [T01–T28](TEST-MATRIX.md) |
| iOS build/test | NOT_RUN trên Windows | NOT_RUN |

## Kiểm kê và bằng chứng

- Baseline có sẵn ANCS, AMS, ghép BLE solicitation, prototype HFP Telecom/MAP SMS, icon catalog và replay emulator. CI đã chạy unit, debug và release Wear OS theo cấu hình repo. Các thay đổi iOS Accessory Extensions nằm ở baseline.
- Kiểm thử queue đầy và ưu tiên 4 cuộc gọi xen một notification thường chạy trên JVM. App và profile đã triển khai chỉ được đánh dấu verified sau nghiệm thu. [Capability matrix](CAPABILITIES.md) · [Khảo sát profile](PROFILE-RESEARCH.md)
- Log emulator ghi Android giới hạn tốc độ cập nhật notification trong burst. WearBridge cache DisplayName ngay, cập nhật label hiển thị khi luồng sự kiện lắng và giãn các lượt cập nhật. Bộ đếm và percentile hiện đo lượt app gọi hệ thống đăng notification. Số thực sự được hệ thống hiển thị, burst 100 và p95 trên firmware Galaxy vẫn cần đo.
- Log kiểm thử chỉ gồm trạng thái build mode, metadata BLE và kết quả replay tổng hợp. Không đính log hệ thống của thiết bị cá nhân.
- Chạy lại trên Windows từ `wearos-app` bằng `./gradlew.bat testDebugUnitTest assembleDebug assembleRelease`, sau đó dùng `python tools/test-ancs-emulator.py emulator-5554`. Để kiểm tra legacy, build `assembleDebug '-Pwearbridge.legacyCompanion=true'` rồi thêm `--legacy-companion` vào lệnh replay. Kịch bản tạo dữ liệu ghép giả trên AVD và khôi phục cấu hình sau khi chạy. Replay không đo liên kết Bluetooth với iPhone.

## Bước nghiệm thu

Chạy T01–T10 và T28 trên Galaxy Watch6 Classic LTE, iPhone 16 Pro và S22 Ultra đang quản lý watch. Ghi N0 và N1 riêng, đo 20 lần reconnect và kiểm tra Pause qua reboot. Tiếp tục phép thử HFP, PBAP, MAP, AMS và soak theo ma trận. [Hồ sơ phát hành](RELEASE-READINESS.md) · [Quyết định companion](IOS-COMPANION-DECISION.md)
