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

## Quyền truy cập

Cả hai API yêu cầu JWT và người dùng tồn tại. Người ngoài match nhận `403 MATCH_FORBIDDEN`; thành viên của match đã huỷ hoặc match không tồn tại nhận `404 MATCH_NOT_FOUND`. Huỷ match giữ lịch sử trong DB nhưng chặn gửi/đọc mới. Request đọc đã được chấp nhận trước khi unmatch có thể vẫn hoàn tất.

Client có thể tải lịch sử khi mở chat rồi dùng `after` để polling tin mới. Gửi lại POST tạo một tin nhắn mới. Client hiển thị nội dung dưới dạng văn bản thuần.

## Kiểm tra

Chạy trong `heartlink/`, dùng riêng PostgreSQL test (cổng 55432):

```bash
docker compose -f docker-compose.test.yml up -d --wait
./mvnw -B verify
docker compose -f docker-compose.test.yml down
```

`verify` chạy cả unit tests và các PostgreSQL integration tests. Xem [testing.md](testing.md) để biết lệnh chạy riêng và vị trí report.

Các ca chat kiểm tra JWT, nội dung và phân trang, lưu tin hai chiều, chặn người ngoài/cursor chéo match, và giữ dữ liệu nhưng chặn truy cập sau unmatch.
