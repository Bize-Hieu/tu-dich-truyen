# Tự Dịch Truyện (Lite) — Samsung Galaxy A13

Ứng dụng Android dịch truyện tranh tiếng Anh → tiếng Việt **100% Offline** bằng Google ML Kit, tối ưu RAM & GPU Mali/Exynos cho Samsung Galaxy A13.

## Tính năng chính
- **Dịch 100% Offline**: Bộ đọc chữ Latin (ML Kit Text Recognition bundled) có sẵn trong APK + từ điển dịch Anh → Việt (~30MB tải 1 lần).
- **Tự ẩn chữ khi cuộn & chống tự dịch chính mình**: Vuốt là ẩn chữ dịch ngay; đứng yên theo thời gian chọn (mặc định 0.75s) mới quét khung hình sạch.
- **Tối ưu RAM & GPU Mali/Exynos**: Hạ ảnh quét về 720px (hoặc Rõ 900px), giải phóng `Image` & `Bitmap` ngay sau khi đọc, sao chép đệm từng dòng tôn trọng `rowStride`, nhớ đệm LRU 350 câu.
- **Xử lý bong bóng thoại thông minh**: Tự gộp dòng/khối gần nhau, hạ chữ IN HOA thành câu tự nhiên trước khi dịch, nới nhẹ khung ngang để chữ tiếng Việt ít bị tràn.
- **Thanh nút nổi gọn ở mép phải**: Kéo lên xuống (`⠿`), tạm dừng/tiếp tục (`⏸`/`▶`), ép quét lại (`↻`), tắt dịch vụ (`✕`).

## Build APK bằng GitHub Actions
1. Tạo repository mới trên GitHub và tải toàn bộ nội dung trong thư mục này lên (gồm `app/`, `.github/`, `settings.gradle`, `build.gradle`, `gradle.properties`).
2. Mở tab **Actions** → chạy workflow **Build APK Tu Dich Truyen** → tải artifact **TuDichTruyen-A13-APK**.
3. Giải nén file zip nhận `app-debug.apk` và cài lên Galaxy A13.
