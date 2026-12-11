# Chat text theo match

Một match đang hoạt động là một cuộc trò chuyện giữa hai người. Tin nhắn lưu trong bảng `messages`, với FK `match_id` đến `matches` và `sender_id` đến `users`. Flyway quản lý schema PostgreSQL.

## Gửi tin

```http
POST /api/v1/matches/42/messages
Authorization: Bearer <access_token>
Content-Type: application/json

{ "content": "Chào bạn!" }
```

Response `201`:

```json
{
  "id": 124,
  "sender_id": 1,
  "content": "Chào bạn!",
  "created_at": "2026-10-28T09:00:00Z"
}
```

Nội dung không được rỗng hoặc chỉ chứa khoảng trắng, tối đa 2.000 ký tự Java. Backend lấy người gửi từ JWT. Gửi tin giữ khoá bản ghi match đến lúc transaction kết thúc; unmatch dùng cùng bản ghi nên phải chờ thao tác gửi hoàn tất hoặc ngược lại. Nếu unmatch hoàn tất trước, request gửi sau sẽ bị từ chối.

## Đọc lịch sử

```http
GET /api/v1/matches/42/messages?limit=20
Authorization: Bearer <access_token>
```

```json
{
  "items": [
    { "id": 124, "sender_id": 1, "content": "Chào bạn!", "created_at": "2026-10-28T09:00:00Z" }
  ],
  "next_before": null
}
```

Tin mới nằm trước, sắp xếp theo ID giảm dần. Để lấy tin cũ, truyền `before` bằng `next_before` của trang trước. `next_before: null` là hết lịch sử. `limit` mặc định 20, cho phép 1–50. Query luôn lọc theo match nên ID cursor của match khác không làm lộ tin nhắn.

## Đọc tin mới

Khi đã hiển thị trang mới nhất, dùng ID lớn nhất đã nhận làm `after`. Với cuộc trò chuyện chưa có tin hoặc khi muốn đọc từ đầu theo thứ tự tăng dần, dùng `after=0`.

```http
GET /api/v1/matches/42/messages?after=124&limit=20
Authorization: Bearer <access_token>
```

```json
{
  "items": [
    { "id": 127, "sender_id": 2, "content": "Chào bạn!", "created_at": "2026-10-28T09:01:00Z" }
  ],
  "next_before": null,
  "next_after": 127,
  "has_more": false
}
```

`after` là ID không âm. Kết quả chỉ chứa tin của match có `id > after`, theo ID tăng dần. Lưu `next_after` sau khi xử lý xong trang. Nếu `has_more` là `true`, lấy trang kế tiếp ngay. Nếu là `false`, giữ cursor cho lần polling sau. Trang rỗng trả lại cursor đầu vào và `has_more: false`. Gửi cả `before` và `after` trong cùng request trả `400 VALIDATION_ERROR`.

Backend đọc tối đa `limit + 1` dòng để xác định `has_more`. Thao tác gửi lấy khóa của match trước khi cấp ID tin nhắn, nên hai lượt gửi cùng match không thể commit đảo thứ tự ID qua đường API. Các ID giữa hai tin của cùng match có thể cách nhau.

## Tín hiệu tin mới qua SSE

Mở `GET /api/v1/notifications/stream` với `Authorization: Bearer <access_token>`. Sau commit, mỗi thiết bị đang kết nối của cả hai thành viên có thể nhận frame sau.

```text
event:message.created
data:{"match_id":42,"message_id":127}

```

Payload gồm hai ID và bỏ trường SSE `id` để dành trường này cho ID thông báo `match.created`. Tín hiệu chỉ báo client gọi API đọc tin bằng `after`. Khi nhận tín hiệu có `message_id` lớn hơn ID đã xử lý của match hiện tại, client đọc đủ các trang bằng `next_after`. Tín hiệu lặp hoặc cũ được bỏ qua theo ID. Nếu thiết bị đã hiển thị tin từ phản hồi `POST`, dùng ID để loại trùng khi đồng bộ và chỉ cập nhật cursor sau khi xử lý trang REST.

Khi kết nối lại, mở stream rồi gọi REST từ cursor đã lưu, kể cả khi chưa có tín hiệu mới. Các tín hiệu đến trong lúc tải backlog sẽ được xử lý sau khi lưu cursor của trang cuối. SSE hoạt động best-effort trên một instance. Nếu JWT hết hạn, lấy access token mới trước khi kết nối lại. Nếu API chat trả `403` hay `404`, dừng đồng bộ cuộc trò chuyện đó. [Giới hạn SSE](T23-Notification-Stream.md)

Chạy [client ví dụ](../examples/chat_sse_recovery.py) từ `heartlink/` bằng Python 3.9 trở lên. Ví dụ dùng `HEARTLINK_ACCESS_TOKEN` từ biến môi trường và in từng tin đọc qua REST dưới dạng JSON. Dùng `--after` để khôi phục cursor khi khởi động lại tiến trình, hoặc `--base-url http://127.0.0.1:8082` khi dùng cổng Docker Compose mặc định.

```powershell
python examples\chat_sse_recovery.py --match-id 42 --after 124
python -B -m unittest discover -s examples -p test_chat_sse_recovery.py
```

## Quyền truy cập

Cả hai API yêu cầu JWT và người dùng tồn tại. Người ngoài match nhận `403 MATCH_FORBIDDEN`; thành viên của match đã huỷ hoặc match không tồn tại nhận `404 MATCH_NOT_FOUND`. Huỷ match giữ lịch sử trong DB nhưng chặn gửi/đọc mới. Request đọc đã được chấp nhận trước khi unmatch có thể vẫn hoàn tất.

Client có thể dùng `after` để polling tin mới khi không mở SSE. Gửi lại POST tạo một tin nhắn mới. Client hiển thị nội dung dưới dạng văn bản thuần.

## Kiểm tra

Chạy trong `heartlink/`, dùng riêng PostgreSQL test (cổng 55432):

```bash
docker compose -f docker-compose.test.yml up -d --wait
./mvnw -B verify
docker compose -f docker-compose.test.yml down
```

`verify` chạy cả unit tests và các PostgreSQL integration tests. Xem [testing.md](testing.md) để biết lệnh chạy riêng và vị trí report.

Các ca chat kiểm tra JWT, nội dung và phân trang, lưu tin hai chiều, chặn người ngoài/cursor chéo match, và giữ dữ liệu nhưng chặn truy cập sau unmatch.

### T30-A — Trace nghiệm thu HTTP

Chạy từ `heartlink/` với PostgreSQL test ở cổng `55432` theo [hướng dẫn kiểm thử](testing.md). Test khởi động server trên cổng ngẫu nhiên và gọi API qua HTTP.

```powershell
.\mvnw.cmd -B '-Dit.test=MatchChatHttpFlowIT' verify
```

Fixture tạo ba tài khoản `alice`, `bob` và `outsider`, mỗi email có hậu tố ngẫu nhiên `@example.test`. Alice và Bob dùng `like` hai chiều, với các key `t30a-alice-like` và `t30a-bob-like`. Test gửi lần lượt `Hello Bob`, `Hello Alice` và `See you soon` cho match vừa tạo. ID trả về từ API được dùng cho các bước tiếp theo.

| Bước | Kết quả cần thấy |
|---|---|
| Đăng ký, login và gợi ý | `201`, `200` và `200`. Alice thấy Bob trong gợi ý, các hồ sơ trả về không chứa email hoặc hash mật khẩu. |
| Hai lượt like và thử lại bằng cùng key | `201`. Lượt like thứ hai tạo match. Gửi lại trả cùng phản hồi. Hai người thấy cùng match và mỗi người có một thông báo riêng. |
| Người ngoài | Danh sách match và thông báo rỗng. Đọc, gửi tin hoặc hủy match của Alice và Bob trả `403 MATCH_FORBIDDEN`. |
| Đọc chat | `before` trả tin cũ theo ID giảm dần. `after` trả tin mới theo ID tăng dần, kể cả khi phải đọc nhiều trang. |
| Hủy match | `204`. Cả hai thành viên không còn thấy match trong danh sách active. Đọc tin cũ, đồng bộ qua `after` và gửi tin đều trả `404 MATCH_NOT_FOUND`. PostgreSQL vẫn giữ đúng ba tin nhắn và hai thông báo. |

Trace lưu tại `target/t30a-http-trace.tsv` với vai trò, HTTP method, đường dẫn, status và mã lỗi. Lần chạy mới ghi lại file này. Trace không ghi JWT, mật khẩu hay nội dung tin nhắn.

### T30-B — Nghiệm thu SSE qua mạng

Chạy từ `heartlink/` với PostgreSQL test. Kịch bản `matchAndChatHintsAreScopedAndReconnectRecoversEachMessageOnce` mở ba kết nối thật trước khi tạo match. Nó đặt một frame kiểm tra thứ tự trong transaction, xác nhận `match.created` và `message.created` chỉ xuất hiện sau commit ở đúng hai thành viên. Kết nối của người ngoài chỉ nhận frame kiểm tra được gửi riêng cho họ.

```powershell
.\mvnw.cmd -B '-Dit.test=MessageCreatedStreamIT,NotificationStreamLifecycleIT,MatchChatHttpFlowIT' verify
python -B -m unittest discover -s examples -p test_chat_sse_recovery.py
```

Sau khi JWT ngắn hạn hết hiệu lực, kết nối cũ kết thúc và mở lại bằng JWT cũ trả `401`. Trong lúc thiết bị offline, đối tác gửi ba tin. Kết nối mới dùng JWT mới rồi đọc bù qua hai trang REST `after`. Test phát lại các hint cũ và trùng qua SSE, xác nhận client không tải lại hoặc hiển thị trùng tin, rồi gửi thêm một tin mới để kiểm tra đồng bộ tiếp tục. Sau unmatch, API đọc/gửi trả `404` và luồng SSE không có hint từ lượt gửi bị từ chối.
