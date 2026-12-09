# Quyết định triển khai No-Companion

## 001. Chế độ build

Build Wear OS mặc định dùng `BuildConfig.LEGACY_COMPANION=false`. Build có `-Pwearbridge.legacyCompanion=true` dành cho phát triển companion cũ và test tương thích. `AncsService` mặc định không tạo `AccessoryReplies`, truy cập cache icon từ companion hay đăng ký characteristic riêng của iOS app. GATT server của ANCS solicitation vẫn cần cho ghép và reconnect theo chế độ quảng bá. Android `CompanionDeviceManager` phục vụ thử nghiệm Telecom qua API hệ thống.

## 002. Quyền sở hữu phiên và danh tính peer

`AncsService` sở hữu ANCS advertiser dùng cho cả ghép và reconnect. Chỉ bắt đầu ghép theo thao tác người dùng và xác nhận trên watch. Ghi địa chỉ mới và chế độ reconnect sau khi peer đã bond, Data Source và Notification Source đều đăng ký thành công. Giữ `AUTO_CONNECT` cho peer đã lưu theo luồng cũ. Thiết bị nâng cấp chỉ có bond hệ thống và chưa có peer do WearBridge lưu cần ghép lại trong WearBridge. Watch xác nhận Classic riêng và lưu lựa chọn gắn với peer ANCS.

Pause lưu trong cấu hình watch. Forget xóa peer, mode, dấu vết dedup và Classic selection/association thuộc WearBridge. OS quản lý các bond Bluetooth. Kiểm tra boot recovery sau khi cấp quyền, và nghiệm thu riêng chế độ cả hai điện thoại. [Android foreground service permissions](https://developer.android.com/about/versions/14/changes/fgs-types-required)

## 003. Tín hiệu dùng để hiển thị notification và cuộc gọi

Giữ các tin nhắn khác UID dù có cùng nội dung. Chỉ dùng fingerprint của iPhone Phone cho missed-call redelivery. Action mang phiên ANCS và UID. Trước lúc ghi GATT, kiểm tra lại phiên, action flag và notification đang hiển thị. [Apple ANCS Specification](https://developer.apple.com/library/archive/documentation/CoreBluetooth/Reference/AppleNotificationCenterServiceSpecification/Specification/Specification.html)

Call category của ANCS cho phép overlay ngay khi đủ điều kiện. Notification VoIP thuộc category khác cần dấu hiệu cuộc gọi và action Answer rõ ràng. Những cuộc gọi VoIP thiếu action này hiển thị dưới dạng notification thường. HFP cần hoàn thành probe trên firmware mục tiêu trước khi hợp nhất UI hoặc thay đổi audio routing.
