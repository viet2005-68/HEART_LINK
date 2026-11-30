# T11 — Projection Gợi Ý, Query-Plan Ban Đầu & Hợp Đồng Cursor

- **Task:** T11 — Projection gợi ý và query-plan ban đầu
- **Base revision:** `692e38b` (`main`)
- **Môi trường đo plan:** Local Docker (`postgres:16-alpine` — PostgreSQL `16.16`, 25.000 `users`, sau `VACUUM ANALYZE`)
- **Nhãn tái lập (theo hợp đồng T02 `benchmark/README.md`):** **Local query-plan probe** — dùng để xác minh cây thực thi (`Merge Anti Join`, `Index Cond`) và số trang bộ đệm (`Shared Hit Blocks`), **không** so ngang trực tiếp CPU/latency máy local với kết quả trên Kaggle.

---

## 1. Thay Đổi Projection & Xác Minh SQL

- `UserRepository.findRecommendations` chuyển từ nạp thực thể đầy đủ `List<User>` sang projection giao diện hẹp `List<UserRepository.RecommendationProjection>` chỉ gồm `id`, `name`, `bio`, giữ nguyên điều kiện loại chính mình (`u.id <> :userId`), anti-join (`not exists` trên `swipes`) và thứ tự `order by u.id`.
- Câu SQL thực tế Hibernate sinh ra (kiểm chứng tự động bằng `StatementInspector` trong `RecommendationProjectionAndQueryPlanIT`):
  ```sql
  select u1_0.id, u1_0.name, u1_0.bio
  from users u1_0
  where u1_0.id <> ?
    and not exists (
        select 1 from swipes s1_0
        where s1_0.swiper_id = ? and s1_0.target_id = u1_0.id
    )
  order by u1_0.id
  fetch first ? rows only
  ```
- **Không đọc/trả dữ liệu thừa:** Không đọc `email`, `password_hash`, `created_at` từ PostgreSQL; không giữ trạng thái entity `User` trong Persistence Context; JSON trả về từ `GET /api/v1/recommendations` chỉ chứa `{ id, name, bio }`.
- **Không tạo index trùng lặp:** Bảng `swipes` giữ nguyên đúng 2 index `swipes_pkey (id)` và `uq_swipe_pair (swiper_id, target_id)`.

---

## 2. Kết Quả `EXPLAIN (ANALYZE, BUFFERS)` Đầu Tiên (`25.000` Users, `LIMIT 20`)

Dữ liệu JSON gốc được sinh tự động tại `target/t11-explain-recommendations.json` khi chạy `./mvnw -B verify`.

| Kịch bản | Lịch sử swipe `H` | Điều kiện cursor | Kế hoạch thực thi PostgreSQL 16.16 | Rows quét `users` | Rows quét `uq_swipe_pair` | `Shared Hit Blocks` | `Execution Time` (local) |
|---|---:|---|---|---:|---:|---:|---:|
| `cold_empty_H0` | `0` | `null` | `Limit` → `Merge Anti Join` (`users_pkey` + `Index Only Scan uq_swipe_pair`) | 20 | 0 | **5** (`3 + 2`) | `0.164 ms` |
| `cold_sparse_H5000` | `5.000` (thưa: cách 4 ID) | `null` | `Limit` → `Merge Anti Join` (`users_pkey` + `Index Only Scan uq_swipe_pair`) | 27 | 7 | **6** (`4 + 2`) | `0.171 ms` |
| `cold_contiguous_H5000` | `5.000` (liên tục `5..5004`) | `null` | `Limit` → `Merge Anti Join` (`users_pkey` + `Index Only Scan uq_swipe_pair`) | 5.020 | 5.000 | **160** (`138 + 22`) | `2.300 ms` |
| `cold_contiguous_H20000` | `20.000` (liên tục `5..20004`) | `null` | `Limit` → `Merge Anti Join` (`users_pkey` + `Index Only Scan uq_swipe_pair`) | 20.020 | 20.000 | **630** (`551 + 79`) | `9.337 ms` |
| `resume_naive_after_20004` | `20.000` (liên tục `5..20004`) | `u.id > 20004` | `Limit` → `Merge Anti Join` (`users_pkey` cond `id > 20004` + `uq_swipe_pair` cond `swiper_id = 4`) | 20 | **20.000** | **83** (`4 + 79`) | `6.229 ms` |
| `resume_sargable_after_20004` | `20.000` (liên tục `5..20004`) | `u.id > 20004` và `s.target_id > 20004` | `Limit` → `Merge Anti Join` (`users_pkey` cond `id > 20004` + `uq_swipe_pair` cond `swiper_id = 4 AND target_id > 20004`) | 20 | **0** | **6** (`4 + 2`) | `0.164 ms` |

### Nhận xét từ Query Plan
1. **Chưa tuyên bố cold-start nhanh hơn:** Khi người dùng đã quẹt dải liên tục ở đầu bảng (`cold_contiguous_H20000`), truy vấn không có cursor vẫn phải duyệt qua `20.020` dòng trên `users_pkey` (`551` blocks) và `20.000` mục trên `uq_swipe_pair` (`79` blocks) mới lấy đủ 20 hồ sơ chưa quẹt (`O(H_prefix)`).
2. **Yêu cầu đẩy cận dưới vào `NOT EXISTS` cho truy vấn Resume:** Bộ tối ưu của PostgreSQL 16 khi chọn `Merge Anti Join` không tự động lan truyền `u.id > :afterId` sang cột `s.target_id` bên trong `NOT EXISTS`. Bổ sung điều kiện tương đương logic `AND s.target_id > :afterId` giúp `Index Only Scan` trên `uq_swipe_pair (swiper_id, target_id)` nhảy thẳng tới vùng `(swiper_id = :userId, target_id > :afterId)`, hạ số block đọc từ `83` xuống **6 blocks** (`0.164 ms`) mà không cần thêm index mới.

---

## 3. Hợp Đồng Cursor Schema Đã Chốt (Dành Cho Task Triển Khai Cursor)

### 3.1. Tham số Request & Cấu trúc Response
- **Request:** `GET /api/v1/recommendations?limit=20&cursor=<after_id>`
  - `limit`: `1..50`, mặc định `20` (`400 INVALID_LIMIT` nếu ngoài khoảng).
  - `cursor` *(tùy chọn)*: `Long` nguyên dương (`> 0`), là `id` của hồ sơ cuối cùng ở trang trước. Nếu `cursor <= 0` hoặc sai kiểu → trả `400 VALIDATION_ERROR`.
- **Response (tương thích ngược với Phase 1):**
  ```json
  {
    "items": [
      { "id": 20005, "name": "User 20005", "bio": "..." }
    ],
    "next_cursor": 20024
  }
  ```
  - Đọc `limit + 1` dòng từ DB: nếu nhận `> limit` dòng thì trả `limit` dòng đầu và đặt `next_cursor = items.getLast().id()`; nếu nhận `<= limit` dòng (hết danh sách) thì đặt `next_cursor = null`.

### 3.2. Hợp đồng Truy vấn Cold / Resume
- **Cold-start (`cursor == null`):**
  ```sql
  SELECT u.id AS id, u.name AS name, u.bio AS bio
  FROM users u
  WHERE u.id <> :userId
    AND NOT EXISTS (
        SELECT 1 FROM swipes s
        WHERE s.swiper_id = :userId
          AND s.target_id = u.id
    )
  ORDER BY u.id
  ```
- **Resume (`cursor != null`):**
  ```sql
  SELECT u.id AS id, u.name AS name, u.bio AS bio
  FROM users u
  WHERE u.id > :cursor
    AND u.id <> :userId
    AND NOT EXISTS (
        SELECT 1 FROM swipes s
        WHERE s.swiper_id = :userId
          AND s.target_id = u.id
          AND s.target_id > :cursor
    )
  ORDER BY u.id
  ```
- **Bất biến nghiệp vụ được bảo toàn:**
  - Luôn giữ `NOT EXISTS` trong cả nhánh Resume để chống gợi ý trùng khi client gửi lại `cursor` cũ hoặc vừa quẹt trên phiên song song.
  - Luôn giữ `u.id <> :userId` và giữ nguyên hành vi hiển thị incoming likes (`s.swiper_id = :userId`).
