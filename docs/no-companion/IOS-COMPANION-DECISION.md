# Quyết định về iOS companion

**Đề xuất tạm thời `DEFER`.** Bản Wear OS mặc định tiếp tục dùng dịch vụ Bluetooth hệ thống. Gate mở sau khi có kết quả M1–M5 trên thiết bị và kết luận M6 theo firmware. Phê duyệt phát triển iOS chờ người dùng ở thời điểm đó.

| Nhu cầu | Bằng chứng và giá trị | Điều kiện cân nhắc iOS |
|---|---|---|
| N0 Settings | N0/N1 chờ T01/T02. Ghép thường chỉ diễn ra một lần. | Nếu N1 thất bại thường xuyên trong thử thực tế, so sánh thời gian ghép và tỉ lệ thành công của onboarding tùy chọn. |
| Text reply và icon gốc | ANCS có action theo notification; text, icon và attachment ngoài capability đó. Giá trị phụ thuộc ứng dụng và tần suất reply. | Accessory Notifications hiện có điều kiện EU cho bản customer. Tính chi phí entitlement, trao đổi khóa, review, lifecycle nền và CI trước khi đề xuất. [Apple Accessory Notifications](https://developer.apple.com/documentation/accessorynotifications) |
| HFP audio | T17 chờ firmware mục tiêu. Nhu cầu gọi định kỳ có giá trị cao. | Cần chứng minh API công khai có đường audio hợp lệ cho watch. Vai trò HF của firmware vẫn là điều kiện độc lập. |
| Camera, pin và tìm iPhone | P2 cần thử theo profile và firmware. | Chỉ cân nhắc API công khai được xác minh, thao tác chủ động và chi phí bảo trì tương xứng. |
| Apple Health | Dự án hiện đặt ưu tiên vào Samsung Health. | Chỉ mở thiết kế HealthKit và kiểm tra quyền nếu nhu cầu thay đổi. |

Nếu mở lại gate, companion sẽ là tùy chọn. ANCS và AMS giữ luồng ghép độc lập. Tính năng Classic tiếp tục được xác minh theo hệ thống và firmware.
