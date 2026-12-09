# Nghiệm thu No-Companion

Thiết bị mục tiêu gồm Galaxy Watch6 Classic LTE, iPhone 16 Pro và Galaxy S22 Ultra đang quản lý watch. Ghi mã máy, firmware/build, phiên bản APK, quyền đã cấp, N0/N1, trạng thái Bluetooth, Wi‑Fi/LTE, Focus và S22 Ultra cho từng lần chạy. Gỡ WearBridge iOS trước khi chạy. N1 có thể dùng công cụ BLE trong lần ghép đầu. Dùng tài khoản, nội dung và số điện thoại thử nghiệm. Chỉ lưu bằng chứng đã che tên, địa chỉ Bluetooth, số điện thoại và nội dung thông báo cá nhân.

Ghi ngày, kết quả `PASS`, `FAIL`, `BLOCKED` hoặc `NOT_RUN`, bước tái lập và bằng chứng. Một lỗi N0 cần ghi điều kiện quan sát rồi chạy N1 riêng. Dùng ADB để cài debug APK và quan sát diagnostics trên thiết bị. Cấp quyền qua giao diện hệ thống.

| ID | Thử nghiệm | Điều kiện đạt | Kết quả |
|---|---|---|---|
| T01 | Ghép N0 | Settings Bluetooth thấy watch, xác nhận đúng iPhone, ANCS ready. | NOT_RUN |
| T02 | Ghép N1 | Kết nối một lần bằng BLE tool. Sau khi đóng hoặc gỡ tool, notification và reconnect vẫn hoạt động. | NOT_RUN |
| T03 | Share System Notifications off/on | Trạng thái báo đúng, retry hữu hạn, khôi phục sau khi cấp lại và chạm Reconnect. | NOT_RUN |
| T04 | Từ chối hoặc thu hồi quyền | Tương tác an toàn khi thiếu từng quyền Bluetooth/thông báo. Cấp lại qua Settings và Retry. | NOT_RUN |
| T05 | Cả hai điện thoại | iPhone nhận diện đúng. Galaxy Wearable, Samsung Health và notification Android hoạt động bình thường. | NOT_RUN |
| T06 | Chỉ iPhone | Tắt Bluetooth S22 Ultra và gửi notification mới từ tài khoản test; watch vẫn nhận. | NOT_RUN |
| T07 | Chỉ Android | iPhone ra ngoài tầm, watch dùng bình thường với Android. Ghi pin khi chờ reconnect. | NOT_RUN |
| T08 | 20 lần reconnect | Ghi thời gian từ khi hai máy sẵn sàng đến lúc ANCS nhận notification mới. Mục tiêu ban đầu ≥19/20 trong 30 giây. | NOT_RUN |
| T09 | Reboot | Reboot từng máy, xác minh best-effort reconnect khi OS cho phép. Ghi riêng thử force-stop. | NOT_RUN |
| T10 | Cancel, Pause, Forget và đổi iPhone | Hủy trước/sau khi phát hiện peer, kiểm tra bond và phiên. Pause qua mở app, Bluetooth off/on và reboot. Forget/đổi peer chỉ tác động trạng thái WearBridge và association của app. | NOT_RUN |
| T11 | Tên, icon và nội dung | Messenger, Zalo, Gmail, Messages và app lạ. Kiểm tra title, body, sender và fallback. | NOT_RUN |
| T12 | 100 notification, burst 20 | So sánh ANCS Added với số đã post. Hai tin giống nhau cùng giây xuất hiện riêng. Ghi số drop và độ trễ. | NOT_RUN |
| T13 | Focus, hidden preview và silent | Thử iPhone/watch khóa. Chỉ hiển thị nội dung iOS giao, tôn trọng silent và DND. | NOT_RUN |
| T14 | Modified, Removed, local dismiss | Update tại chỗ, Removed xóa trên watch. Dismiss trên watch giữ nguyên trạng thái đọc trên iPhone. | NOT_RUN |
| T15 | Lọc theo app | Bật/tắt Messenger, kiểm tra các app còn lại vẫn nhận. | NOT_RUN |
| T16 | SIM call | Kiểm tra incoming, answer, decline và remote end. Ghi iPhone hay watch thực hiện thao tác. | NOT_RUN |
| T17 | HFP audio | iPhone Audio liệt kê watch, thử hai chiều mic/loa trong 10 cuộc gọi khi đã chọn route, có và không có S22 Ultra. | NOT_RUN |
| T18 | VoIP | Thử riêng Messenger, Zalo, FaceTime, WhatsApp và Telegram. Báo theo alert, control, audio và caller ID. | NOT_RUN |
| T19 | Call waiting cùng Android/eSIM | Nguồn cuộc gọi chính xác, native route hoạt động. Ghi UI/chuông trùng và thao tác nhầm nếu có. | NOT_RUN |
| T20 | Missed call và câu “đang gọi” trong chat | Không bật incoming overlay cho missed call hay chat thường. | NOT_RUN |
| T21 | PBAP consent | Tra đúng peer. Kết quả mơ hồ không chọn tên. Xóa cache khi tắt quyền. | NOT_RUN |
| T22 | MAP SMS khóa màn hình | Gửi tiếng Việt tới số test lấy từ MAP, xác nhận ở đầu nhận. Ghi trạng thái OBEX riêng. | NOT_RUN |
| T23 | MAP timeout hoặc đổi peer | Kết quả mơ hồ báo unconfirmed, không tự gửi lại. Đổi peer loại draft/recipient cũ. | NOT_RUN |
| T24 | MAP loại tin khác | Ghi riêng listing, đọc và gửi MMS/iMessage/RCS. Kiểm tra không fallback SMS ngầm. | NOT_RUN |
| T25 | AMS | Kiểm tra metadata, command được iPhone cung cấp và lựa chọn nguồn khi S22 Ultra/watch cũng phát media. | NOT_RUN |
| T26 | Soak và pin | 24h/72h, ghi crash/ANR và đo drain A/B cùng workload, AOD và mạng. | NOT_RUN |
| T27 | Spike profile P2 | Mỗi profile có bằng chứng thành công hoặc giới hạn theo firmware. | NOT_RUN |
| T28 | Samsung Health | Ghi workout khi S22 Ultra vắng mặt, đồng bộ khi hai thiết bị gặp lại. | NOT_RUN |

## HFP trước khi thay đổi UI gọi

1. Ghép bằng T01/T02 rồi kiểm tra route Audio trên iPhone khi nhận cuộc gọi SIM. Thử mic và loa hai chiều theo T17.
2. Quan sát Samsung Phone và quyền association qua UI. Ghi component HFP, xác nhận account ID khớp peer đã chọn bằng kết quả so sánh đã che định danh, ghi quyền và route quan sát được. Lặp lại với S22 Ultra offline và với cuộc gọi Android/eSIM.
3. Nếu chỉ system Phone có quyền, dùng đường thao tác hệ thống. Nếu firmware không hỗ trợ HFP HF, ghi blocker theo model/build và thử action ANCS riêng. Sau khi đặt được nguồn và route, mới xét hợp nhất UI và mở rộng điều khiển.
