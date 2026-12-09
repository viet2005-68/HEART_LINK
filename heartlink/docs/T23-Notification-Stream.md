# T23 — Giới hạn luồng thông báo SSE

`GET /api/v1/notifications/stream` dùng JWT qua `Authorization: Bearer`. Các kết nối và sự kiện thuộc về một instance. `match.created` được đưa vào hàng đợi sau khi transaction commit, với ID thông báo và payload `{notification_id, match_id}` như trước.

## Cấu hình

| Biến môi trường | Mặc định | Ý nghĩa |
|---|---:|---|
| `HEARTLINK_SSE_MAX_CONNECTIONS` | 256 | Số kết nối trên mỗi instance |
| `HEARTLINK_SSE_MAX_PER_USER` | 3 | Số kết nối của một user trên mỗi instance |
| `HEARTLINK_SSE_WRITER_THREADS` | 4 | Số luồng ghi SSE, giới hạn thêm bởi số kết nối tối đa |
| `HEARTLINK_SSE_PENDING_PER_CONNECTION` | 16 | Số frame đang chờ trên mỗi kết nối |

Vượt giới hạn theo user trả `429 SSE_USER_LIMIT`. Hết chỗ trên instance hoặc đang shutdown trả `503 SSE_CAPACITY_EXHAUSTED`. `429 RATE_LIMITED` vẫn là lỗi riêng của bộ giới hạn tần suất và có `Retry-After`.

Mỗi kết nối có tối đa một tác vụ chờ chạy trong executor, với hàng đợi tác vụ giới hạn bằng số kết nối tối đa. Writer nhường luồng sau mỗi frame. Khi hàng đợi của một kết nối đầy, dispatcher bỏ các frame chưa gửi và đánh dấu đóng kết nối đó. Writer xử lý đóng sau lượt ghi đang chạy. Nếu việc ghi socket đang chặn, thời điểm đóng thực tế còn phụ thuộc vào servlet container. Giới hạn trên vẫn áp dụng trong thời gian đó. Client kết nối lại và dùng REST để đồng bộ dữ liệu đã lưu.

Nếu executor từ chối task trong lúc shutdown hoặc do race ở capacity boundary, stream
được complete và registry bị remove ngay cả khi servlet container không phát callback
completion. Tương tự, lỗi runtime từ emitter được coi là terminal cho connection và
được cleanup idempotent; một connection lỗi không giữ lại slot global/per-user.

Actuator công bố các gauge `heartlink.sse.connections`, `heartlink.sse.dispatch.active` và `heartlink.sse.dispatch.queued`. Bộ đếm `heartlink.events` ghi `sse_connection_rejected`, `sse_queue_overflow` và `sse_dispatch_rejected` với outcome `failure`. Metrics sử dụng nhãn cố định.

Unit smoke tests kiểm tra routing tới nhiều device, cap user/global, thứ tự frame,
queue overflow chỉ đóng connection quá tải, và cleanup sau lỗi writer. Network
integration test kiểm tra cap và chỉ phát match event đã commit; kiểm tra slow-reader,
JWT expiry và shutdown lifecycle thuộc T24.

## Điểm tích hợp T22

Inject `UserEventStream` và gọi `publish(userId, eventName, eventId, payload)` từ listener `AFTER_COMMIT`. Gọi một lần cho mỗi người nhận. Port chỉ gửi đến các thiết bị đang kết nối của user đó. Payload nên là một record bất biến chứa các ID cần để client tải dữ liệu qua REST. Với `message.created`, có thể dùng `eventId = null` để giữ SSE `id` hiện tại dành cho ID lịch sử thông báo. Luồng SSE không replay lịch sử từ `Last-Event-ID`.
