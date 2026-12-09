# Khảo sát profile No-Companion

Môi trường hiện có Wear OS emulator API 36. Thử nghiệm bên dưới cần Galaxy Watch6 Classic LTE, iPhone 16 Pro và S22 Ultra với firmware được ghi trong [ma trận nghiệm thu](TEST-MATRIX.md). Tính năng thử nghiệm chỉ chạy khi người dùng chọn đúng iPhone và bấm nút test trên đồng hồ.

Sau khi người kiểm thử bấm **Settings → Export diagnostics**, có thể lấy tệp qua ADB `adb pull /sdcard/Android/data/com.wearos.ancsbridge/files/Documents/WearBridgeLogs/wearbridge-diagnostics.txt`. Mỗi lần xuất ghi đè bản chẩn đoán cũ. Báo cáo chứa metadata và bộ đếm, các trường định danh thiết bị và nội dung cá nhân được loại bỏ.

## M3 — HFP

1. Dùng **iPhone features → Paired iPhone** để xác nhận Classic peer. Mở **Bluetooth profile tests → Check advertised profiles**, xuất báo cáo từ **Settings → Diagnostics**. `hfp=true` chỉ ghi mục quảng bá của iPhone.
2. Từ **Bluetooth calls**, dùng **Grant Bluetooth call access** nếu firmware cung cấp màn hình xác nhận association. Khi cuộc gọi SIM thử đang đổ chuông, kiểm tra Samsung Phone và menu Audio trên iPhone. Trong diagnostics, `hfp_selected_account_calls` chỉ đếm account HFP hệ thống khớp địa chỉ peer và association. `hfp_system_route` ghi route Telecom chỉ khi có đúng một cuộc gọi và account đó khớp. Route này là quan sát hệ thống. Xác nhận mic và loa ở hai đầu theo T17.
3. Lặp với S22 Ultra đang kết nối và offline, với cuộc gọi Android/eSIM và từng app VoIP. Nếu chỉ system UI có quyền, dùng system UI. Chỉ xây đối chiếu ANCS/HFP và mở Answer on watch khi chứng minh được HFP route lẫn định danh trên firmware mục tiêu.

Fallback hiện tại là action ANCS do iPhone cung cấp và thao tác trong màn hình gọi hệ thống. WearBridge không gọi API định tuyến từ luồng thử nghiệm. [Android InCallService](https://developer.android.com/reference/android/telecom/InCallService)

## M4 — AMS và PBAP

- **AMS.** Watch chỉ hiện các media command do phiên AMS công bố. Khi iPhone gửi text bị cắt, app thử đọc đầy đủ một lần qua Entity Attribute, giới hạn dữ liệu và giữ bản rút gọn nếu không thể đọc. Dùng tùy chọn **iPhone media controls** để chọn có hiển thị phiên iPhone trên watch. T25 kiểm tra cả iPhone, S22 Ultra và media local. [Apple AMS](https://developer.apple.com/library/archive/documentation/CoreBluetooth/Reference/AppleMediaService_Reference/Specification/Specification.html)
- **PBAP.** Chạy SDP trước để ghi PSE. Trên iPhone bật chia sẻ liên hệ nếu xuất hiện. Trong **Bluetooth profile tests**, xác nhận **Read contact sample**. Phép thử dùng secure RFCOMM và chỉ đọc tối đa 24 vCard với tên/số. Báo cáo chỉ giữ số bản ghi hợp lệ hoặc mã lỗi. Thử parser và tra số đầy đủ với fixture trên JVM. Giao diện danh bạ, cache dài hạn và caller lookup chờ PBAP hoạt động trên firmware mục tiêu. [Bluetooth PBAP](https://www.bluetooth.com/specifications/specs/phone-book-access-profile-1-2-3/) · [Android BluetoothDevice](https://developer.android.com/reference/android/bluetooth/BluetoothDevice)

## M5 — MAP

Ở **SMS inbox**, người kiểm thử yêu cầu refresh, chọn sender do listing MAP cung cấp rồi bấm **Read message** nếu cần. Gửi từ màn hình ghi nguồn iPhone và số người nhận thử nghiệm. Ghi bốn kết quả `Accepted by iPhone`, `Rejected`, `Not sent`, `Unconfirmed`. Sau `Unconfirmed`, kiểm tra iPhone trước khi gửi lại. Chỉ thiết bị nhận có thể xác nhận giao tin.

Phiên đọc/gửi gắn với Classic peer đã chọn. Kiểm tra T22–T23 với iPhone khóa và thay đổi peer có chủ đích. Ghi T24 riêng cho MMS, iMessage, RCS và MNS khi có môi trường để quan sát. Runtime thử nghiệm chỉ xử lý SMS_GSM/SMS_CDMA. [Bluetooth MAP](https://www.bluetooth.com/specifications/specs/message-access-profile/)

## M6 — Profile bổ sung

| Hướng | Kết luận hiện tại | Bằng chứng còn cần |
|---|---|---|
| A2DP sink và AVRCP | Diagnostics ghi nếu SDP công bố A2DP Source phía iPhone. SDK công khai có `BluetoothA2dp` và AMS điều khiển media. Cần xác minh role sink trên firmware watch. | T27. Kiểm tra watch xuất hiện như audio destination và phát được media từ iPhone khi S22 Ultra còn kết nối. [Android BluetoothA2dp](https://developer.android.com/reference/android/bluetooth/BluetoothA2dp) |
| HID camera | DEFERRED vì đăng ký HID Device tạm vô hiệu HID Host Android. Chờ core coexistence và có điều kiện thử camera riêng. | T27 nếu cần. Kiểm tra role có sẵn, tác động HID host và hành vi camera chỉ khi mở Camera. [Android BluetoothHidDevice](https://developer.android.com/reference/android/bluetooth/BluetoothHidDevice) |
| Proximity | Có trạng thái mất/kết nối lại và số liệu qua diagnostics. `readRemoteRssi` là phép đo trên liên kết đang kết nối. Cảnh báo chủ động chờ hiệu chỉnh debounce và đo pin. | T08, T26–T27. [Android BluetoothGatt](https://developer.android.com/reference/android/bluetooth/BluetoothGatt#readRemoteRssi()) |
| Pin iPhone | Diagnostics ghi có hay không có Battery Service trên đúng phiên GATT. | T27. Xác nhận đặc tính đọc được và giá trị đổi theo iPhone thực tế trước khi hiện phần trăm. [Bluetooth Battery Service](https://www.bluetooth.com/specifications/specs/battery-service/) |
| Siri | DEFERRED đến khi có kết quả HFP. Public `BluetoothHeadset.startVoiceRecognition` áp dụng cho đối tượng headset ở đầu bên kia. | Cần bằng chứng đường lệnh từ watch HF tới iPhone AG. [Android BluetoothHeadset](https://developer.android.com/reference/android/bluetooth/BluetoothHeadset#startVoiceRecognition(android.bluetooth.BluetoothDevice)) |
| Find iPhone | DEFERRED. Theo dõi trạng thái kết nối trong WearBridge. Find My network có chương trình chứng nhận phụ kiện riêng. | Cần API hệ thống cho việc yêu cầu iPhone phát tín hiệu từ phụ kiện. [Apple MFi](https://mfi.apple.com/account/accessory-search?ps_full_site=1) |
