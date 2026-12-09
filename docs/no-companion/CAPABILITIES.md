# Khả năng No-Companion

Trạng thái `CORE_EXISTS` và `PROTOTYPE` phản ánh mã hiện có. `RESEARCH` là khả năng cần khảo sát, `DEFERRED` là ngoài phạm vi hiện tại. Chỉ dùng `VERIFIED` hoặc `BLOCKED` khi có bằng chứng trên đúng thiết bị và firmware. Xem [ma trận nghiệm thu](TEST-MATRIX.md) để ghi bằng chứng.

| ID | Khả năng | Trạng thái | Bằng chứng và giới hạn |
|---|---|---|---|
| C01 | Ghép BLE không companion | CORE_EXISTS | ANCS solicitation, xác nhận thiết bị trên watch. N0 Settings và N1 BLE tool một lần chờ T01–T02. |
| C02 | Reconnect, Bluetooth off/on và boot | CORE_EXISTS | Chỉ peer đã lưu. Có Pause/Resume/Forget, cần T05–T10 và đo thời gian reconnect. |
| C03 | Added/Modified/Removed | CORE_EXISTS | Emulator replay sự kiện tổng hợp. Cùng nội dung và khác UID được giữ với chat. Cần T11–T14 trên iPhone. |
| C04 | Action ANCS | CORE_EXISTS | Apple cung cấp action trên từng notification. Emulator kiểm tra cập nhật nhãn và action không xác nhận. |
| C05 | Tên, icon và lọc app | CORE_EXISTS | ANCS DisplayName, local icon fallback, app/category rules và ẩn preview. Chờ T11–T15. |
| C06 | History, haptics và diagnostics | CORE_EXISTS | History phiên opt-in, vibration channel, bộ đếm và export do người dùng chọn. Cần xác minh rung và đo pin trên watch. |
| C07 | Báo cuộc gọi và action trên iPhone | CORE_EXISTS | Emulator kiểm tra call overlay và chat đề cập cuộc gọi. T16, T18–T20 chờ thiết bị. |
| C08 | Âm thanh hai chiều trên watch và kết thúc cuộc gọi | PROTOTYPE | `IPhoneInCallService` quan sát account HFP hệ thống khớp Classic peer và association. Điều khiển cuộc gọi thuộc system UI trong lúc chờ T16–T19. |
| C09 | Caller ID và hợp nhất ANCS/HFP | PROTOTYPE một phần | ANCS và Telecom xử lý riêng. Cần bằng chứng C08 trước khi hợp nhất. |
| C10 | Gọi đi, redial, DTMF, mute, hold, call waiting | RESEARCH | Sau C08. Giữ nguyên vai trò của Samsung Phone và eSIM. |
| C11 | Danh bạ, tra số và call history | PROTOTYPE | Có thử nghiệm PBAP mẫu consented, shared OBEX và parser/lookup JVM. Chờ peer, transport và T21. |
| C12 | Đọc và trả lời SMS | PROTOTYPE | MAP listing/read/reply gắn peer. Có kiểm thử UTF-8, đổi peer và mất phản hồi. Cần xác minh MAS, chia sẻ tin nhắn và kết quả giao tin. |
| C13 | MMS, iMessage, RCS, MAP event và read status | RESEARCH | Khảo sát từng loại và MNS riêng. |
| C14 | Điều khiển media iPhone | CORE_EXISTS | AMS và Media3 có unit test. T25 cần xác minh nguồn và command trên thiết bị. |
| C15 | Phát âm thanh media trên watch | RESEARCH | A2DP sink và AVRCP tùy OEM. |
| C16 | Nút chụp ảnh | RESEARCH | Cần role HID công khai và thử với Camera mở. |
| C17 | Cảnh báo mất kết nối | RESEARCH | Cần đo debounce và độ tin cậy của proximity. |
| C18 | Pin iPhone | RESEARCH | Diagnostics quan sát GATT Battery Service khi kết nối. Cần firmware cung cấp level hợp lệ trước khi hiện pin. |
| C19 | Ping iPhone và Siri | RESEARCH | Cần API hoặc route công khai và thao tác người dùng. |
| C20 | Trả lời text từ notification của app bất kỳ | DEFERRED | Companion cũ nằm trong build tùy chọn. ANCS chỉ gửi action ID. |
| C21 | Icon và attachment gốc | DEFERRED | Bản mặc định dùng catalog trên watch. |
| C22 | Apple Health, Live Activities và file transfer | DEFERRED | Ngoài roadmap no-companion. |
