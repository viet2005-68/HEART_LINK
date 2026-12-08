# T09 — Khóa transaction theo cặp swipe

## Bối cảnh

Luồng swipe cần tuần tự hóa hai hướng A–B và B–A để lần xử lý sau thấy lượt like đã commit của lần trước. Khóa độc quyền cả hai dòng user cũng buộc A–B chờ A–C, dù hai transaction ghi vào hai cặp khác nhau.

## Quyết định

Lấy `pg_advisory_xact_lock(bigint)` trước khi đọc user hoặc kiểm tra swipe. `PairLockRepository` yêu cầu transaction của bên gọi và dùng cùng kết nối PostgreSQL với `SwipeService`. `READ_COMMITTED` giữ một snapshot mới cho truy vấn swipe ngược chiều sau khi chờ khóa. Các ràng buộc unique và transaction ghi swipe, match, thông báo vẫn áp dụng.

Mã khóa là 64 bit đầu của SHA-256 trên prefix UTF-8 `heartlink:swipe-pair:v1:` và hai ID đã sắp xếp, mỗi ID mã hóa dưới dạng `long` big-endian. Hai hướng của cùng cặp dùng một mã; toàn bộ 64 bit của mỗi ID tham gia tính hash. Namespace tách đầu vào swipe khỏi các tính năng khác dùng advisory lock. Va chạm hash 64 bit có thể hiếm khi khiến hai cặp độc lập chờ nhau; các truy vấn và ràng buộc cơ sở dữ liệu vẫn phân biệt hai cặp.

Giới hạn chờ lấy khóa là 2 giây. Sau khi lấy được khóa, service khôi phục `lock_timeout` trước đó cho phần giao dịch còn lại. Khi PostgreSQL báo SQLSTATE `55P03` ở bước lấy khóa, transaction rollback và API trả `503 SWIPE_LOCK_TIMEOUT`, cho phép client thử lại. PostgreSQL giải phóng khóa khi commit hoặc rollback, kể cả khi `swipe` tham gia transaction bên ngoài.

## Tích hợp

Các instance ghi swipe vào cùng database cần dùng cùng phiên bản mã khóa. Khi chuyển từ bản khóa dòng user sang bản khóa theo cặp, cần ngừng nhận lượt quẹt và để các transaction cũ kết thúc trước khi bật writer mới. T14 có thể đặt chỗ idempotency trước khi gọi `swipe` trong cùng transaction. Khóa gửi tin và hủy match giữ cơ chế riêng.

Các test xác nhận mã khóa ổn định với ID lớn, like hai chiều tạo một match, swipe trùng trả `409`, và A–C có thể commit khi A–B giữ khóa còn B–A trả `503`. Sau rollback, B–A thử lại thành công.

## Kết quả kiểm thử

Chạy `.\mvnw.cmd -B verify` bằng JDK 23 (biên dịch cho Java 21) và PostgreSQL 16.8 test riêng tại `127.0.0.1:55432`.

- Nhánh T09 từ `main` `903904d`: 46 unit và 33 integration test đạt. Log `target/t09-verify.log`.
- Worktree tạm kết hợp T09, T08 (`b556d70`) và test T10 (`29c4f52`): 50 unit và 38 integration test đạt. Log `target/t09-t08-t10-verify.log`.
