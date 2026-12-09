## Tính năng chính

- **Quét hộp thư TikTok đa tầng & siêu nhanh:** Tự cuộn, chặn tài nguyên nặng (video/font/telemetry) trong WebView chạy ngầm và quét danh sách đoạn chat cá nhân & nhóm chat kèm tên hiển thị, ảnh đại diện và số ngày chuỗi.
- **Lên lịch chạy ngầm bền bỉ (`AlarmManager` + `WorkManager`):** Hỗ trợ hẹn giờ cố định hằng ngày hoặc lặp theo chu kỳ giờ, tự động có lưới dự phòng `WorkManager` khi máy có mạng trở lại hoặc bị OEM hạn chế nền, tự khôi phục lịch sau khi khởi động lại máy, tự bỏ qua các mục đã có chuỗi hôm nay và tùy chọn gửi sớm khi pin yếu.
- **Xử lý Captcha & hết phiên thông minh:** Nhận diện tức thì tường Captcha hoặc phiên đăng nhập hết hạn, hiển thị nút **Mở đăng nhập / Giải Captcha** ngay trên thông báo và tự động chạy bù ngay khi xác minh xong.
- **Quản lý danh sách linh hoạt:** Gửi ngay cho riêng từng mục trong menu 3 chấm, lọc nhanh theo trạng thái (`Tất cả`, `Chưa gửi`, `Đang lỗi`, `Đang tắt`), nhập/xuất JSON, thử lại các mục lỗi trong ngày, lưu tệp JSON tách biệt an toàn (`filesDir/streak_store/`) và xuất log chẩn đoán.
- **Tùy chỉnh tin nhắn:** Gửi tin nhắn cố định (mặc định `🔥🔥🔥`) hoặc bật chế độ xáo trộn 50 mẫu tin nhắn tự nhiên.
- **Giao diện Material 3 Expressive mượt 120fps:** Hỗ trợ Dynamic Color (Material You) và bảng màu Flame-Rose & Honey-Ember hài hòa cho Sáng/Tối, tương thích cạnh-tới-cạnh và cử chỉ Predictive Back.
- **100% xử lý cục bộ:** Không máy chủ trung gian, không theo dõi; cookie phiên chỉ lưu trong WebView hệ thống của thiết bị.

## Tải về

Tải file cài đặt **`StreakKeeper-arm64.apk`** (standalone APK, kiến trúc `arm64-v8a`, Android 8.0+) trong mục [Releases](https://github.com/tnyfishy/StreakKeeper/releases).

## Build từ mã nguồn

Yêu cầu **JDK 21** và **Android SDK** (`compileSdk 37`, `build-tools 36.0.0`).

1. Tạo file `local.properties` trỏ tới Android SDK:
   ```properties
   sdk.dir=/path/to/Android/Sdk
   ```
2. *(Tùy chọn)* Tạo file `keystore.properties` (không theo dõi bởi Git) để ký bản release:
   ```properties
   storeFile=/path/to/release.jks
   storePassword=your_store_password
   keyAlias=your_alias
   keyPassword=your_key_password
   ```
3. Build bản release tối ưu R8 (`arm64-v8a`):
   ```bash
   ./gradlew :app:assembleRelease
   ```
   APK xuất ra tại `app/build/outputs/apk/release/app-release.apk`.
