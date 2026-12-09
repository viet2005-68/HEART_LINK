# T24 — SSE slow-reader và lifecycle regression

## Thay đổi

- Thêm `NotificationStreamLifecycleIT` kiểm thử SSE qua HTTP thật: client ngừng đọc và queue đầy, ngắt kết nối, JWT hết hạn, shutdown, gọi close lặp và nhiều thiết bị cùng user.
- Kiểm tra sau cleanup các gauge `heartlink.sse.connections`, `heartlink.sse.dispatch.active` và `heartlink.sse.dispatch.queued` đều về `0`.
- Thêm gauge `heartlink.sse.dispatch.threads` để kiểm chứng tổng worker thread của pool không vượt cấu hình.
- Sửa lifecycle trong `NotificationStream`: xóa connection ngay cả khi servlet timeout đã tự đóng response; xóa connection sau `complete` hoặc `completeWithError` để không phụ thuộc vào callback completion chạy sau đó.
- Kiểm tra REST notification history vẫn lấy được match đã bỏ lỡ khi SSE đã ngắt.

## Cấu hình kiểm tra tài nguyên

Integration test dùng giới hạn nhỏ để tái hiện tải dễ lặp:

| Giới hạn | Giá trị |
| --- | ---: |
| Tổng SSE connection | 2 |
| SSE connection mỗi user | 2 |
| Writer thread | 1 |
| Pending event mỗi connection | 1 |
| Hàng đợi executor | 2 (theo `maximum-connections`) |
| Worker thread tối đa sau cleanup | 1 (core thread có thể còn sống khi ứng dụng tiếp tục chạy) |

Ở tình huống slow-reader, publisher phải phát hiện queue overflow và hoàn thành lượt publish dưới 2 giây. Test đọc lại stream sau đó để xác nhận server hoàn tất việc đóng; các gauge connection, worker đang chạy và task đang chờ phải về `0`, tổng worker thread không vượt `1`.

Client đang idle có thể được phát hiện ngắt kết nối ở lần heartbeat kế tiếp (chu kỳ 15 giây). Test chờ tối đa 22 giây cho tình huống đó. Timeout JWT và shutdown được kiểm tra riêng.

## Kết quả đã chạy

- `mvn -B "-Dmaven.repo.local=target/.m2-cache" -DskipTests test-compile` — **BUILD SUCCESS**.
- `-Dit.test=NotificationStreamLifecycleIT` qua Failsafe — **5 test, 0 failure, 0 error, 0 skipped**.
- `-Dit.test=NotificationStreamIT,NotificationStreamLifecycleIT` qua Failsafe — **6 test, 0 failure, 0 error, 0 skipped**. Bao gồm kiểm tra stream T23 về quota và recipient.
- `mvn verify` — **71 unit test pass**; integration suite chạy 58 test nhưng có 17 error do một số integration test khác kết nối trực tiếp tới `127.0.0.1:55432`/`localhost:55432`, trong khi môi trường hiện tại chỉ có PostgreSQL test tại `127.0.0.1:55832`. T24 và T23 được chạy riêng với URL `55832` và đều pass. Toàn bộ integration suite chưa được xác nhận xanh trong môi trường này.

Lệnh chạy integration T23/T24 trên PowerShell:

```powershell
$env:SPRING_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:55832/heartlink_test'
mvn -B "-Dmaven.repo.local=target/.m2-cache" "-Dit.test=NotificationStreamIT,NotificationStreamLifecycleIT" failsafe:integration-test failsafe:verify
```

## Giới hạn kiểm chứng

- Các gauge hiện có đo số SSE connection trong registry, worker đang chạy và task trong dispatcher queue; chúng không đo tổng số thread của JVM hay socket TCP ở hệ điều hành.
- Không chạy full-message integration của T30 và không sửa chat service/API.
- Full integration suite cần PostgreSQL test lắng nghe ở cổng `55432` hoặc cần các test độc lập kia được cấu hình dùng URL test hiện tại.
