# T11 & T12 — Projection Gợi Ý, Query-Plan & Cursor Seek API

- **Tasks:** T11 (Projection & Query-Plan ban đầu) + T12 (Cursor seek API & Resume client)
- **Môi trường đo plan:** Local Docker (`postgres:16-alpine` — PostgreSQL `16.16`, 25.000 `users`, sau `VACUUM ANALYZE`)
- **Nhãn tái lập (theo hợp đồng T02 `benchmark/README.md`):** **Local query-plan & resume probe** — dùng để xác minh cây thực thi (`Merge Anti Join`, `Index Cond`), số trang bộ đệm (`Shared Hit Blocks`) và tách biệt chi phí cold-start so với resume; **không** trộn hay so ngang trực tiếp CPU/latency máy local với số liệu trên Kaggle.

---

## 1. Projection `id / name / bio` & Anti-Join

- `UserRepository.findRecommendations` và `UserRepository.findRecommendationsAfter` trả về `List<UserRepository.RecommendationProjection>` chỉ gồm `id`, `name`, `bio`.
- Không đọc `email`, `password_hash`, `created_at` từ PostgreSQL; không giữ snapshot entity `User` trong Persistence Context; JSON từng phần tử chỉ chứa `{ id, name, bio }`.
- Bảng `swipes` giữ nguyên đúng 2 index `swipes_pkey (id)` và `uq_swipe_pair (swiper_id, target_id)` (không tạo index trùng lặp).

---

## 2. Kết Quả `EXPLAIN (ANALYZE, BUFFERS)` (`25.000` Users, `LIMIT 20`)

| Kịch bản | Lịch sử swipe `H` | Điều kiện cursor | Kế hoạch thực thi PostgreSQL 16.16 | Rows quét `users` | Rows quét `uq_swipe_pair` | `Shared Hit Blocks` | `Execution Time` (local) |
|---|---:|---|---|---:|---:|---:|---:|
| `cold_empty_H0` | `0` | `null` | `Limit` → `Merge Anti Join` (`users_pkey` + `Index Only Scan uq_swipe_pair`) | 20 | 0 | **5** (`3 + 2`) | `0.164 ms` |
| `cold_sparse_H5000` | `5.000` (thưa: cách 4 ID) | `null` | `Limit` → `Merge Anti Join` (`users_pkey` + `Index Only Scan uq_swipe_pair`) | 27 | 7 | **6** (`4 + 2`) | `0.171 ms` |
| `cold_contiguous_H5000` | `5.000` (liên tục `5..5004`) | `null` | `Limit` → `Merge Anti Join` (`users_pkey` + `Index Only Scan uq_swipe_pair`) | 5.020 | 5.000 | **160** (`138 + 22`) | `2.300 ms` |
| `cold_contiguous_H20000` | `20.000` (liên tục `5..20004`) | `null` | `Limit` → `Merge Anti Join` (`users_pkey` + `Index Only Scan uq_swipe_pair`) | 20.020 | 20.000 | **630** (`551 + 79`) | `9.337 ms` |
| `resume_naive_after_20004` | `20.000` (liên tục `5..20004`) | `u.id > 20004` | `Limit` → `Merge Anti Join` (`users_pkey` cond `id > 20004` + `uq_swipe_pair` cond `swiper_id = 4`) | 20 | **20.000** | **83** (`4 + 79`) | `6.229 ms` |
| `resume_sargable_after_20004` | `20.000` (liên tục `5..20004`) | `u.id > 20004` và `s.target_id > 20004` | `Limit` → `Merge Anti Join` (`users_pkey` cond `id > 20004` + `uq_swipe_pair` cond `swiper_id = 4 AND target_id > 20004`) | 20 | **0** | **6** (`4 + 2`) | `0.164 ms` |

### Báo riêng lợi ích Resume và giới hạn Cold-Start
1. **Lợi ích khi Resume (`cursor` hợp lệ từ phiên trước):** Nhờ đồng thời seek `u.id > :afterId` trên `users_pkey` và `s.target_id > :afterId` trên `uq_swipe_pair(swiper_id, target_id)`, truy vấn trang kế tiếp ở `H = 20.000` chỉ đọc **6 blocks (`0.164 ms`)** thay vì **630 blocks (`9.337 ms`)** (giảm **105x** số block đọc).
2. **Giới hạn Cold-Start (`cursor` bỏ trống):** Khi mở phiên mới hoàn toàn không có `cursor`, server không được phép suy đoán mốc từ `MAX(target_id)` (vì nếu lịch sử swipe thưa hoặc quẹt nhảy cóc một ID lớn sẽ làm mất vĩnh viễn toàn bộ ứng viên chưa quẹt nằm trước `MAX(target_id)`). Do đó cold-start vẫn duyệt từ đầu dãy ID theo chi phí `O(H_prefix)`.

---

## 3. Hợp Đồng Cursor Seek API Đã Triển Khai (T12)

### 3.1. Request, Cursor Format & Validation
- **Endpoint:** `GET /api/v1/recommendations?limit=20&cursor=<opaque_token>`
  - Không truyền `cursor`: giữ nguyên hành vi cũ (cold-start từ đầu theo `u.id ASC`).
  - `limit`: `1..50`, mặc định `20`; ngoài khoảng trả `400 INVALID_LIMIT`.
  - `cursor`: chuỗi opaque Base64URL không padding mã hóa cấu trúc có phiên bản và phạm vi:
    ```text
    Base64URL_NoPadding("v1:rec:<userId>:<afterId>")
    ```
  - **Validation nghiêm ngặt (`400 INVALID_CURSOR`):** Từ chối chuỗi rỗng, quá `128` ký tự, chứa padding `=` hoặc ký tự không chuẩn Base64URL, không canonical round-trip, sai phiên bản (`!= v1`), sai phạm vi (`!= rec`, ví dụ truyền nhầm cursor của `/api/v1/notifications`), khác `userId` trong JWT, hoặc `afterId < 1`.

### 3.2. Response & Quy tắc Trang Cuối
```json
{
  "items": [
    { "id": 20005, "name": "User 20005", "bio": "..." }
  ],
  "next_cursor": "djE6cmVjOjQ6MjAwMjQ"
}
```
- Service đọc lookahead `limit + 1` dòng (`PageRequest.of(0, limit + 1)`):
  - Nếu trả về `> limit` dòng: cắt `limit` phần tử đầu cho `items`, cấp `next_cursor = encode(userId, items.getLast().id())`.
  - Nếu trả về `<= limit` dòng (kể cả khi số dòng còn lại vừa khít `limit`): đặt `next_cursor = null` ngay ở trang cuối, không cần gọi thêm một trang rỗng.

### 3.3. Client Resume Mẫu & Bảo Toàn Pending IDs
- Script mẫu: `benchmark/recommendation_resume_client.py`
- Khi client tải một trang 20 hồ sơ nhưng người dùng mới quẹt 5 hồ sơ rồi đóng phiên, `next_cursor` của server đang trỏ sau phần tử thứ 20. Do đó client **bắt buộc lưu cặp `{ pending, next_cursor }`**:
  - Lần mở lại tiếp theo rút hết 15 hồ sơ trong `pending` trước, rồi mới gọi `GET /api/v1/recommendations?limit=20&cursor=<next_cursor>`.
  - Tuyệt đối không lấy `MAX(target_id)` làm checkpoint.
- Lệnh tự kiểm chứng offline:
  ```bash
  python benchmark/recommendation_resume_client.py --self-test
  ```
- Lệnh chạy tiếp tục phiên với server thật:
  ```bash
  python benchmark/recommendation_resume_client.py \
    --base-url http://localhost:8080 \
    --token "<ACCESS_TOKEN>" \
    --user-id 1 \
    --state-file /tmp/reco_state_u1.json \
    --page-size 20 \
    --consume 5 \
    --swipe-action like
  ```
