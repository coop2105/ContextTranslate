# ContextTranslate

Ứng dụng Android hỗ trợ dịch trực tiếp nội dung trên màn hình (truyện tranh, game, tài liệu, web...) bằng bong bóng nổi tiện lợi.

## Cài đặt

1. Vào mục **Releases** bên phải trang này để tải file **`ContextTranslate.apk`** mới nhất.
2. Mở file APK vừa tải để cài đặt trên điện thoại Android.
3. Cấp quyền **Hiển thị trên ứng dụng khác (Overlay)** và **Chụp màn hình** khi sử dụng.
4. *(Tùy chọn)* Nhập API key để dùng chế độ Dịch AI. Có thể dùng **API key miễn phí từ Google AI Studio** (yêu cầu tài khoản 18+).

## Cách sử dụng

- **Nhấn 1 lần nút nổi:** Bật chế độ dịch từng từ.
- **Nhấn 2 lần nút nổi:** Dịch toàn bộ nội dung trên màn hình hiện tại.
- **Chuyển chế độ dịch:** Chuyển đổi linh hoạt giữa **Dịch thường (ML Kit - offline)** và **Dịch AI** trong cài đặt/menu ứng dụng.
- **Chạm lại nút nổi hoặc bấm vào màn hình:** Ẩn bản dịch.
- **Nguyên nhân dịch chậm (ở chế độ AI):** Thường do nghẽn mạng, máy chủ nhà cung cấp trả lỗi quá tải (`503`) / giới hạn tốc độ (`429`), hoặc hết thời gian chờ phản hồi (timeout). Khi đó ứng dụng sẽ tự động chuyển sang model dự phòng.

## Tính năng chính

- **Bong bóng nổi tiện lợi:** Kéo thả di chuyển, thao tác nhanh bằng nhấn 1 lần hoặc 2 lần.
- **Dịch thường (Offline) & Dịch AI:** Hỗ trợ Google ML Kit và nhiều nhà cung cấp AI (Gemini, OpenAI, Claude, OpenRouter, Groq, DeepSeek, xAI hoặc máy chủ tùy chỉnh) bằng API key cá nhân.
- **Đa ngôn ngữ:** Hỗ trợ dịch 2 chiều (Việt, Anh, Nhật, Hàn, Trung,...) kèm nút đảo chiều.
- **Quản lý bộ thuật ngữ & xưng hô:** Tạo nhiều bộ riêng cho từng bộ truyện/game (ví dụ: One Piece,...).
- **Tùy chỉnh hiển thị:** Đổi font chữ (`Sans`, `Serif`, `Mono` hoặc file `.ttf`/`.otf`) và thanh kéo chỉnh **cỡ chữ bản dịch (60% - 150%)**.
- **Xuất Anki Flashcard (`.tsv`):** Tự động lưu từ/câu đã dịch và xuất ra file `.tsv` để nhập trực tiếp vào Anki/AnkiDroid.

## Quyền riêng tư

Ứng dụng không có máy chủ riêng, không yêu cầu đăng nhập và không thu thập dữ liệu cá nhân. Ảnh chụp màn hình chỉ xử lý tạm trên RAM để nhận diện chữ (OCR) và không lưu vào bộ nhớ máy. Khi dùng chế độ Dịch AI, chỉ đoạn văn bản đã quét được gửi tới nhà cung cấp AI bằng chính API key của bạn.

Lưu ý khi dùng **API key miễn phí từ Google AI Studio**: Google có thể xem xét dữ liệu gửi lên để cải thiện mô hình. Không nên quét/dịch các **nội dung nhạy cảm** như mật khẩu, mã OTP, thông tin thẻ/ngân hàng, số CCCD, số điện thoại, địa chỉ, tin nhắn riêng tư hoặc tài liệu y tế/pháp lý.
