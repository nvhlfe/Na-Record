# Na Record Studio

## Studio 1.2 — project-safe storage and recovery

- Default project saves are self-contained: audio is embedded in the `.thuam` package, so it can be opened after files are moved or on another phone.
- Working audio for a new project is kept alongside it at `Documents/NaRecord/DuAn/<project-id>/audio`; the project package is stored in the same project folder.
- Legacy v5 projects automatically retry their saved URI, exact path, then a narrow scan of NaRecord's old and new folders. It never scans unrelated user folders.
- The phone layer panel now uses full-width sliders and a two-column action layout with 48 px touch targets.
- An interrupted recording is journaled to the app's private storage in short chunks. On next launch, the app offers to restore it as a new voice layer; it is only discarded after successful decoding.
- On phones, project controls no longer draw under the Android status bar, timeline lanes are compact, and the selected layer opens in a dismissible contextual sheet.

Ứng dụng **Studio đa track** cho Android, xây lại từ Na Record. Bản này giữ nguyên lõi timeline đã có: nạp nhạc nền, tạo nhiều layer, thu đè đúng vị trí playhead, cắt/chia/dời/fade clip, mixer, EQ/hiệu ứng, lưu project và trộn xuất MP3/WAV.

## Có trong bản Studio 1.0

- Nạp MP3, WAV, M4A, AAC làm nhạc nền hoặc hiệu ứng.
- Tạo nhiều layer nhạc/hiệu ứng/thu âm; ARM layer rồi thu đè tại playhead.
- Kéo clip để dời, kéo tay nắm để co ngắn, chia clip và tạo fade; không phá huỷ file gốc.
- Mixer: volume, pan, mute/solo từng layer; hiệu ứng giọng gồm EQ, compressor, gate, reverb và echo.
- Trộn toàn project ra MP3 192 kbps hoặc WAV; lưu/mở project `.thuam`, có tự lưu.
- Thu nền bằng foreground service, thông báo trạng thái và chống ngủ màn hình trong khi thu/xuất.
- Lưu/xuất theo mảnh vào file tạm, đồng bộ xuống đĩa trước khi công bố; sau đó đọc lại toàn bộ file để kiểm tra đúng số byte. File hỏng hoặc rỗng sẽ bị xoá thay vì báo lưu thành công.
- Project `.thuam` được lưu vào Downloads, âm thanh xuất vào Music; nếu thiết bị từ chối vị trí chính, app thử thư mục dự phòng và báo đúng vị trí thực tế.
- Điều chỉnh UI điện thoại: vùng chạm timeline/trim lớn hơn, tab cuộn ngang, nút thao tác tối thiểu 44–48 dp và giảm kích thước biểu tượng trang trí.

## Build APK

### Cách 1 — GitHub Actions (không cần Android Studio)

1. Tạo repository GitHub mới, rồi tải toàn bộ thư mục này lên nhánh `main`.
2. Mở tab **Actions** và cho phép workflow `Build Android APK` chạy.
3. Khi chạy xong, mở workflow gần nhất → **Artifacts** → tải `NaRecordStudio-debug-apk`.
4. Giải nén và cài `app-debug.apk` trên điện thoại. Android sẽ hỏi quyền cài ứng dụng không rõ nguồn gốc lần đầu.

### Cách 2 — Android Studio

1. Cài Android Studio với Android SDK Platform 35 và JDK 17.
2. Mở thư mục này bằng Android Studio.
3. Chọn **Build > Build APK(s)**. APK debug sẽ ở `app/build/outputs/apk/debug/app-debug.apk`.

Để phát hành lâu dài, tạo khóa ký release riêng trong Android Studio. Không dùng `debug.keystore` của app cũ.

Mỗi lần build GitHub cũng chạy Android Lint. Lint được lưu thành báo cáo riêng và không chặn APK debug; lỗi biên dịch thực sự vẫn làm workflow dừng. Tải artifact `NaRecordStudio-lint-report` để xem các khuyến nghị trước khi phát hành.

## UX đã điều chỉnh cho Studio trên điện thoại

- Timeline có layer header rộng hơn; tay nắm trim rộng 34 px để dễ kéo bằng ngón tay.
- Các thao tác chỉnh sâu nằm trong panel layer sau khi chọn clip; màn chính vẫn ưu tiên thêm layer, định vị và thu.
- Mixer và hiệu ứng tách tab, tránh phải nhồi nhiều icon/slider vào cùng màn hình.
- Mọi nút chạm chính có chiều cao tối thiểu 44 px; tab vẫn nhìn đủ trên máy nhỏ nhờ cuộn ngang.
