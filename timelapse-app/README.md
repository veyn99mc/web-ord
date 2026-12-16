# Timelapse

App Android chỉ quay timelapse, theo kiểu iPhone: khoảng cách giữa các khung hình
tự giãn dần trong lúc quay, nên quay 10 phút hay nhiều tiếng thì video xuất ra
cũng chỉ khoảng 20-40 giây ở 30fps.

## Tính năng

- Mở app là vào camera, một nút quay duy nhất
- Tự giãn khung hình: bắt đầu 0,5 giây/khung, vượt 1200 khung thì bỏ cách một
  khung và gấp đôi khoảng cách (giống iPhone)
- Chọn ống kính góc siêu rộng / chính / tele (theo phần cứng máy)
- Quay 1080p hoặc 4K, chạm lấy nét, khoá AE/AF, lưới 1/3
- Dừng quay là xuất MP4 vào thư mục Movies/Timelapse

## Tải APK

Xem mục Releases của repo, tải file `timelapse.apk`.

## Build

GitHub Actions tự build khi push thay đổi trong thư mục này
(workflow `.github/workflows/build-timelapse.yml` ở gốc repo).
Build tay: `gradle -p timelapse-app assembleDebug` (JDK 17, Gradle 8.9).
