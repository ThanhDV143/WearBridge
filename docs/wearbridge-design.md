# Thiết kế WearBridge cho Galaxy Watch6 Classic LTE và iPhone

Tài liệu này ghi lại thiết kế và các thử nghiệm ở baseline. Ưu tiên hiện tại và kết quả triển khai nằm trong [trạng thái no-companion](no-companion/STATUS.md).

WearBridge đưa thông báo và cuộc gọi từ iPhone lên Galaxy Watch để người dùng đọc, phản hồi và xử lý ngay trên cổ tay. Bản đầu tiên tập trung vào thông báo ổn định. Đàm thoại qua đồng hồ và trả lời tin nhắn được đưa vào sản phẩm theo kết quả kiểm chứng của từng kênh.

## Thiết bị và phạm vi

- **Đồng hồ mục tiêu** là Galaxy Watch6 Classic LTE chạy One UI 8.0 Watch, dùng với eSIM chưa kích hoạt. Samsung Việt Nam liệt kê `SM-R955F` cho bản 43 mm và `SM-R965F` cho bản 47 mm. Ghi mã máy thực tế và số bản dựng firmware khi kiểm thử. [Samsung 43 mm](https://www.samsung.com/vn/support/model/SM-R955FZKAXXV/) · [Samsung 47 mm](https://www.samsung.com/vn/support/model/SM-R965FZKAXXV/)
- **Điện thoại mục tiêu** là iPhone 16 Pro chạy iOS 27.2.1. Đồng hồ đã qua thiết lập ban đầu. WearBridge ghép đồng hồ với iPhone ở vai trò phụ kiện Bluetooth sau bước này. [Bản phát hành iOS 27.2.1](https://developer.apple.com/news/releases/release-20261109b/) · [Tương thích thiết bị của Samsung](https://www.samsung.com/us/support/answer/ANS10004668/)
- **Phạm vi sản phẩm** gồm ghép nối, thông báo, cuộc gọi từ iPhone và phản hồi tin nhắn cá nhân khi nền tảng hỗ trợ. Hệ thống Samsung giữ quyền quản lý eSIM, ứng dụng Điện thoại và các cuộc gọi phát sinh trực tiếp trên đồng hồ. Đồng bộ Health nằm ngoài phạm vi tài liệu này.
- **Phạm vi ứng dụng** gồm mọi ứng dụng iPhone có dữ liệu hoặc thao tác mà một kênh tích hợp của WearBridge hỗ trợ. Các ứng dụng có cùng khả năng dùng chung luồng xử lý. Messenger, Zalo, Telegram, WhatsApp và Messages là ví dụ kiểm thử.
- **Triển khai cơ sở** chạy cục bộ qua Bluetooth. App iOS hỗ trợ ghép nối và các tính năng bổ sung. Theo mã hiện tại, đồng hồ có thể dùng ANCS sau khi ghép bằng luồng `Pair Without App` và được iPhone cấp quyền chia sẻ thông báo. [Hướng dẫn ghép nối hiện tại](../README.md#pairing-without-the-companion-app)

Tài liệu này chốt hướng thiết kế. Trạng thái tương thích của WearBridge với đúng cặp thiết bị trên còn chờ kiểm thử thực tế.

## Kiến trúc

```mermaid
flowchart LR
    A["Dịch vụ ANCS của iPhone"] <-->|"BLE GATT"| B["WearBridge trên watch"]
    C["App WearBridge trên iPhone"] <-->|"BLE GATT tùy chỉnh"| B
    D["Dịch vụ AMS của iPhone"] <-->|"Điều khiển media hiện có"| B
    E["Điện thoại trên iPhone"] <-->|"HFP cần xác minh"| F["Điện thoại hệ thống trên watch"]
    G["Dịch vụ tin nhắn của iPhone"] <-->|"MAP cho SMS cần xác minh"| B
    H["Accessory Notifications của iOS"] <-->|"Extension và BLE khi đủ điều kiện"| B
```

| Thành phần | Vai trò trong mã hiện tại |
|---|---|
| BLE trên Wear OS | `BleConnectionManager` thực hiện kết nối GATT, khám phá dịch vụ, đăng ký Data Source trước Notification Source và kết nối lại. Ghép có app iOS dùng `autoConnect`. Ghép qua `Pair Without App` quảng bá để iPhone khởi tạo lại kết nối. |
| Thông báo | `AncsService` nhận sự kiện ANCS, yêu cầu thuộc tính, ráp phản hồi bị phân mảnh và đăng thông báo Wear OS. `appIdentifier` giúp nhận diện ứng dụng. `NotificationUID` thuộc phiên ANCS hiện tại. |
| Cuộc gọi | `AncsService` nhận sự kiện cuộc gọi và dùng `AncsConnectionService` với tài khoản Telecom `self-managed`, hoặc giao diện dự phòng của app. Nút nghe hoặc từ chối gọi action ANCS tương ứng. |
| App iOS | `PeripheralManager` hỗ trợ ghép nối và dịch vụ BLE riêng. `CallStateObserver` có thể cung cấp trạng thái cuộc gọi. Quick Reply hiện chuyển câu mẫu khi từ chối cuộc gọi tới Shortcut, hiện thông báo cần chạm tiếp khi app ở nền. |

[Kết nối BLE](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ble/BleConnectionManager.kt) · [ReconnectMode](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ble/ReconnectMode.kt) · [AncsService](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ancs/AncsService.kt) · [AncsConnectionService](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ancs/AncsConnectionService.kt) · [PeripheralManager](../ios-app/AncsBridge/BLE/PeripheralManager.swift) · [QuickReplyLauncher](../ios-app/AncsBridge/BLE/QuickReplyLauncher.swift)

## Thông báo và kết nối lại

1. Dùng hai luồng ghép có sẵn để kiểm tra trên iOS 27.2.1. Giao diện chỉ báo **Đã kết nối thông báo** khi đăng ký ANCS thành công. Trạng thái Bluetooth đã ghép và trạng thái nhận thông báo cần phân biệt để người dùng biết lúc nào cần kiểm tra **Share System Notifications**.
2. Hiển thị thông báo từ mọi ứng dụng mà iOS chuyển qua ANCS theo quyền người dùng đã cấp. Dùng chung luồng hiển thị người gửi, nguồn và bản xem trước khi có dữ liệu. Khi đã bật **App replies** và cấp quyền chuyển tiếp cho companion, watch ưu tiên `sourceIcon` do iOS cung cấp theo bundle ID của ứng dụng, kể cả thông báo không có thao tác trả lời. Khi ảnh đến sau, watch cập nhật thông báo đang hiển thị mà không rung lại. Khi chưa có ảnh, watch dùng các icon dự phòng hiện có. Kiểm tra riêng chế độ khóa, bản xem trước bị ẩn, thông báo im lặng và Focus. Giữ mức hiển thị riêng tư của nội dung đã nhận.
3. Dùng cùng thông báo Wear OS cho sự kiện cập nhật trong một phiên. Khi iPhone gửi sự kiện xóa, dọn thông báo tương ứng trên watch. Nút tác động lên iPhone chỉ xuất hiện khi iOS cung cấp action và nhãn phù hợp. Xóa cục bộ trên watch và đánh dấu đã đọc trong ứng dụng nguồn là hai thao tác có ý nghĩa riêng.
4. Dùng cờ `PreExisting` và cơ chế lọc phát lại để giảm báo trùng khi kết nối lại. Luồng hiện xử lý tin mới ngay khi phiên ANCS hoạt động. Khi mất phiên, dọn thông báo và thao tác gắn với UID của phiên cũ. Cần xác minh trên iPhone các ca tin mới đến ngay sau khi kết nối lại và thông báo cũ phát lại.

[Đặc tả vòng đời và action ANCS](https://developer.apple.com/library/archive/documentation/CoreBluetooth/Reference/AppleNotificationCenterServiceSpecification/Specification/Specification.html) · [Source icon của Apple](https://developer.apple.com/documentation/accessorynotifications/accessorynotification/sourceicon) · [Icon dự phòng](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ancs/AppIconMapper.kt) · [Bộ lọc phát lại](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ancs/RedeliveryFilter.kt)

## Cuộc gọi từ iPhone

### Cuộc gọi di động

Mục tiêu là đồng hồ báo cuộc gọi đến, nhận hoặc từ chối được và khi chọn nghe trên watch thì mic cùng loa watch hoạt động hai chiều. ANCS cung cấp sự kiện và action khi iOS công bố chúng. Âm thanh và điều khiển cuộc gọi qua watch cần xác minh ở kết nối HFP của hệ thống.

Dự án `galaxy-watch-ios` báo cáo đàm thoại thành công với iPhone 17 qua HFP trên thiết bị ghi mã `SM-R945F`. Samsung liệt kê mã này là **Watch6 44 mm LTE**. Kết quả tham chiếu áp dụng cho mẫu máy đó. Phép thử trên Watch6 Classic LTE cần quan sát iPhone có liệt kê watch trong menu **Âm thanh**, cuộc gọi có xuất hiện trong hệ thống điện thoại watch và mic cùng loa có hoạt động ở hai chiều. Phiên thử dùng Bluetooth và eSIM chưa kích hoạt. [Báo cáo và mã tham chiếu](https://github.com/asp616848/galaxy-watch-ios/blob/main/docs/ARCHITECTURE.md#calls-and-the-hands-free-profile-hfp) · [Bảng mã máy Samsung](https://images.samsung.com/is/content/samsung/assets/in/unpacked/ANNEXURE-A.pdf#page=27)

Nếu xác minh được HFP, tích hợp trên cơ sở nhận diện được cuộc gọi từ iPhone và để hệ thống định tuyến âm thanh. `TelecomManager.isInCall()` có thể trả về `true` cho cuộc gọi do WearBridge tự đăng ký hoặc một cuộc gọi khác trên watch. Một giá trị boolean chung vì thế chưa đủ để chọn cuộc gọi cần thao tác. Khi đường HFP không khả dụng, giao diện có thể hiện **Nghe trên iPhone** nếu iOS cung cấp action ANCS tương ứng. [Phạm vi API `TelecomManager`](https://developer.android.com/reference/android/telecom/TelecomManager) · [Đường nghe hiện tại](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ancs/AncsCallConnection.kt)

### Cuộc gọi qua ứng dụng

Dùng chung luồng cho ứng dụng VoIP khi iOS cung cấp tín hiệu tương đương. Kiểm chứng ba mức độc lập **báo cuộc gọi**, **nhận hoặc từ chối** và **đàm thoại hai chiều**. Ưu tiên danh mục cuộc gọi do iOS cung cấp. Khi thông báo thiếu tín hiệu đủ rõ để nhận diện cuộc gọi, hiển thị như thông báo thường. Mã hiện có luật dựa vào nội dung cho một số ứng dụng. Khi mở rộng các luật này, thử tiếng Việt, cuộc gọi nhỡ và tin chat chứa từ liên quan đến gọi điện để tránh báo chuông nhầm. [CallDetection](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ancs/CallDetection.kt)

## Trả lời tin nhắn

| Loại | Thiết kế và điều kiện triển khai |
|---|---|
| **SMS** | Khảo sát Bluetooth Message Access Profile (MAP). Apple xác nhận iPhone hỗ trợ trả lời tin đến qua MAP 1.4. Cần chứng minh watch truy cập được dịch vụ trên iOS 27.2.1 và gửi thực tế khi iPhone khóa. Chỉ hiện **Trả lời SMS** khi xác định được tin gốc và người nhận từ dữ liệu MAP. [Xác nhận của kỹ sư Apple](https://developer.apple.com/forums/thread/772378) |
| **Thông báo có thao tác trả lời văn bản** | Khảo sát `Accessory Notifications` với `AccessorySetupKit`, các extension và entitlement Apple yêu cầu. Dùng chung luồng trả lời cho mọi ứng dụng mà thông báo cụ thể có action `textInput` và hệ thống cho phép chuyển phản hồi. Apple cho phép phát triển và thử nghiệm ở mọi khu vực. Bản cài dành cho người dùng yêu cầu iPhone đang ở EU và Apple Account thuộc EU. Ghi kết quả theo ứng dụng và loại thông báo để xác định khả năng thực tế của luồng chung. [Điều kiện của Apple](https://developer.apple.com/documentation/accessorynotifications) · [Extension và entitlement](https://developer.apple.com/documentation/accessorytransportextension/receiving-ios-notifications-on-an-accessory) · [Gửi văn bản phản hồi](https://developer.apple.com/documentation/accessorynotifications/responding-to-forwarded-notifications) |

ANCS tiếp tục đưa thông báo và action có sẵn lên watch. Action ANCS chỉ mang mã hành động và `NotificationUID`, nên việc thêm ô nhập Wear OS không tự tạo được kênh gửi văn bản. SMS, RCS và iMessage cần kết quả kiểm thử riêng. [Định dạng lệnh hiện tại](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ancs/ControlPointWriter.kt)

Khi một kênh gửi đã được kiểm chứng, hiển thị **Đang gửi**, **Đã gửi** hoặc **Chưa xác nhận** theo phản hồi thực tế của kênh. Một lần ghi BLE thành công chỉ xác nhận thao tác ở tầng BLE. Khi mất kết nối sau khi người dùng bấm gửi, đồng hồ hiển thị trạng thái chưa xác nhận để tránh gửi lặp ngoài ý muốn.

## Các mốc triển khai và nghiệm thu

| Mốc | Tiêu chí đạt trên cặp máy mục tiêu |
|---|---|
| **1. Thông báo dùng hằng ngày** | Ghép được và nhận thông báo iOS chuyển tiếp. Thử với các ứng dụng ví dụ và ít nhất một ứng dụng chưa có ánh xạ icon riêng. Kiểm tra khi iPhone khóa, hiển thị đúng nội dung iOS cấp, một thông báo cho một sự kiện mới. Tự nhận lại sau khi ra/vào vùng Bluetooth và khởi động lại watch. Tin mới đến ngay sau khi kết nối lại vẫn xuất hiện. |
| **2. Cuộc gọi di động** | Kiểm chứng báo chuông khi watch khóa và đang sạc. Thử nghe trên watch, nghe trên iPhone, từ chối và đầu bên kia cúp. Chỉ công bố **đàm thoại trên watch** khi iPhone định tuyến đúng thiết bị, hai đầu nghe được nhau và thao tác kết thúc tác động đúng cuộc gọi. Màn hình báo chuông đóng khi cuộc gọi kết thúc. |
| **3. Trả lời SMS** | Dùng MAP để trả lời ít nhất một SMS vào đúng số bằng chữ tiếng Việt khi iPhone khóa. Xác minh trên máy nhận. Thử mất Bluetooth giữa lúc gửi để kiểm tra trạng thái và tránh gửi trùng. |
| **4. Trả lời thông báo và cuộc gọi VoIP** | Thử luồng chung với ứng dụng có và thiếu action nhập văn bản, kiểm tra nút trả lời chỉ xuất hiện khi dùng được. Ghi ba mức hỗ trợ VoIP cho từng trường hợp đã thử. Cùng một tín hiệu và khả năng từ iOS cho cùng một hành vi trên watch, kể cả với ứng dụng chưa có xử lý riêng. |

Mỗi lần kiểm thử ghi mã watch, phiên bản và bản dựng của hai hệ điều hành, kiểu ghép, trạng thái Bluetooth, khóa màn hình và kết quả quan sát. Với thông báo, ghi thêm số lần thiếu hoặc lặp và thời gian nhận sau khi kết nối lại. Với cuộc gọi, ghi thiết bị phát âm thanh quan sát được trên iPhone. Rà quyền và API của mọi thay đổi về cuộc gọi để bảo đảm quyền quản lý eSIM, vai trò ứng dụng Điện thoại và đường gọi trực tiếp thuộc hệ thống Samsung.

Dùng dữ liệu thử và xóa nội dung tin nhắn, số điện thoại, tên liên hệ và địa chỉ Bluetooth khỏi log chia sẻ. [Quy ước báo cáo kiểm thử](../CONTRIBUTING.md)

### Kiểm thử trên máy ảo Wear OS

Build bằng `testDebugUnitTest assembleDebug`, khởi động AVD và chạy `python wearos-app/tools/test-ancs-emulator.py emulator-5554` từ thư mục gốc. Thay serial theo `adb devices`. Script cài bản debug, đưa gói ANCS giả qua bộ phân tích và kiểm tra dữ liệu icon giả trên các thông báo thực sự được đăng vào hệ thống. Các mốc cần Bluetooth hay âm thanh hai chiều được nghiệm thu trên thiết bị thật. [Script kiểm thử AVD](../wearos-app/tools/test-ancs-emulator.py)

### Cài và kiểm thử các luồng nâng cao

1. Cài APK debug lên watch từ máy đã ghép ADB. Ghép thông báo iPhone như trong README. Trong **iPhone features → Paired iPhone**, chọn đúng iPhone đã ghép qua Bluetooth của hệ thống. Nếu iPhone chưa xuất hiện, mở **Bluetooth settings** trên watch để kiểm tra ghép Bluetooth Classic. Việc ghép ANCS qua BLE có thể chưa tạo kết nối Classic. [Ghép thông báo ANCS](../README.md#pairing-without-the-companion-app)
2. Với **HFP**, mở **Bluetooth calls → Grant Bluetooth call access** trước khi gọi thử. Trong cuộc gọi đến, kiểm tra nút **Bluetooth call** trên màn hình WearBridge hoặc mở **Bluetooth calls** từ trang tính năng. Chỉ điều khiển trực tiếp mục cuộc gọi xuất hiện trong danh sách iPhone đã chọn. Nếu máy không cung cấp tài khoản HFP nhận diện được cho app companion, dùng **Open system call screen** để kiểm tra khả năng nhận cuộc gọi qua ứng dụng Điện thoại của Samsung. Thử nghe ở hai đầu và cúp từ watch. [API dành cho app companion cuộc gọi](https://developer.android.com/reference/android/telecom/InCallService)
3. Với **SMS**, mở **SMS inbox → Refresh SMS inbox** sau khi iPhone nhận một SMS thử. Nếu iPhone có cài đặt chia sẻ tin nhắn cho phụ kiện Bluetooth này, bật và thử lại. Chọn người gửi từ dữ liệu MAP, đối chiếu số hiển thị, nhập câu tiếng Việt và kiểm tra máy nhận. Khi watch báo chưa xác nhận, kiểm tra iPhone trước khi gửi lại. [Khả năng MAP bên iPhone](https://developer.apple.com/forums/thread/772378)
4. Với **App replies**, trên Mac có Xcode và iOS SDK 26.5 trở lên, chạy `xcodegen generate --spec project-accessory.yml` trong `ios-app`. Mở `AncsBridge.xcodeproj`, chọn cùng Apple Development Team cho app và ba extension. Provisioning phải cấp App Group cho app, Transport và Security, cùng entitlement Apple ghi trong cấu hình cho từng extension. Nếu dùng App Group riêng của team, đồng bộ định danh trong cấu hình XcodeGen và `WatchAccessoryConfiguration.swift`. Build và cài app iOS có chữ ký vào iPhone. Bản XcodeGen mặc định vẫn phục vụ ANCS và Quick Reply cũ. [Cấu hình bản iOS có extensions](../ios-app/project-accessory.yml) · [Apple yêu cầu cho các extension](https://developer.apple.com/documentation/accessorytransportextension/receiving-ios-notifications-on-an-accessory)
5. Ghép ANCS trước. Trên watch bật **iPhone features → App replies**. Trên app iOS vào **Settings → App replies on watch → Select watch**, chọn Galaxy Watch rồi bấm **Allow notification replies**. Tạo một thông báo thử có ô trả lời trên iPhone, đợi nó xuất hiện trong **App replies**, rồi gửi phản hồi. Thử thêm một ứng dụng chưa có icon dự phòng riêng và một thông báo không có ô trả lời để kiểm tra icon trong thông báo của watch. Thông báo và rung vẫn do ANCS đảm nhiệm để tránh báo trùng. Apple cho phép phát triển và thử nghiệm ở mọi khu vực. Bản cài cho người dùng yêu cầu iPhone và Apple Account thuộc điều kiện EU. [Accessory Notifications](https://developer.apple.com/documentation/accessorynotifications)

Ghi kết quả riêng cho ghép HFP, âm thanh hai chiều, đọc và gửi SMS qua MAP, nhận thông báo có action nhập văn bản và chuyển phản hồi qua Apple. Nếu đổi iPhone hoặc tắt **App replies** trên watch, thực hiện lại bước chọn phụ kiện và xin quyền để thiết lập khóa cho phiên ghép mới.

### Thu log để bổ sung icon thủ công

Cài bản watch mới. WearBridge tự ghi log vào `source-icons.log` trong thư mục dữ liệu trên watch, kể cả khi watch rời máy tính. Lịch sử còn sau khi khởi động lại ứng dụng hoặc watch. Mỗi file tối đa 1 MiB. Khi file đầy, WearBridge lưu bản vừa đầy thành `source-icons.previous.log` và bắt đầu file mới. Gỡ ứng dụng hoặc xóa dữ liệu ứng dụng sẽ xóa lịch sử.

Khi muốn xem lại, kết nối ADB với watch và tải thư mục log về máy tính. Nếu có nhiều thiết bị, thêm `-s SERIAL` ngay sau `adb` với serial của watch trong `adb devices`.

```powershell
adb pull /sdcard/Android/data/com.wearos.ancsbridge/files/Documents/WearBridgeLogs .
```

Mỗi dòng ghi thời gian UTC, bundle ID và trạng thái của lần quan sát đó. `received` là watch nhận và giải mã được ảnh. `missing` là một thông báo được iOS chuyển tiếp có `sourceIcon` trống. `unusable` là iOS có ảnh nhưng companion không tạo được ảnh để gửi. `invalid_image` là watch nhận ảnh nhưng không đọc được ảnh theo định dạng và giới hạn hiện tại. `fallback` là lúc đăng thông báo ANCS, watch chưa có ảnh để dùng. Icon có thể đến sau dòng `fallback`. Để nhận các trạng thái từ iOS, dùng companion đã hỗ trợ log icon và bật **App replies**. Log này không chứa nội dung thông báo hay dữ liệu ảnh.

Ưu tiên kiểm tra các bundle ID thường gặp `missing` hoặc `unusable` và chưa có lần nào `received` trong phiên thử. Dùng bundle ID đúng hoa thường từ dòng `fallback` để bổ sung vào `appIconMap`. [Ánh xạ icon dự phòng](../wearos-app/app/src/main/java/com/wearos/ancsbridge/ancs/AppIconMapper.kt)
