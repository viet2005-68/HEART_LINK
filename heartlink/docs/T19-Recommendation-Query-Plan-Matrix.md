# T19 — Ma Trận Query Plans Cold / Resume & Shortlist Tối Ưu Gợi Ý

- **Phụ trách:** Khang (T19)
- **Base commit:** `main` @ `016c340` (đã tích hợp T02, T07, T11, T12)
- **Snapshot cố định:** `30.000` `users`, schema chuẩn Flyway `V1` + `V2`, chạy `VACUUM ANALYZE users, swipes`, `LIMIT 21` (`limit=20 + 1` lookahead của T12), lặp 5 lần sau warm-up cho mỗi ô (`95` ô × `5` = `475` lượt đo `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`).
- **Nhãn môi trường (theo hợp đồng T02):** `local_docker_probe` (`postgres:16-alpine` — PostgreSQL `16.16`). Dùng để so sánh kế hoạch thực thi và số trang bộ đệm (`Shared Hit Blocks`) trên cùng một snapshot/máy; không trộn trực tiếp số ms local với bảng số liệu Kaggle.
- **Artifacts đi kèm:**
  - Bảng tổng hợp 95 ô: `benchmark/plans/t19_plan_matrix_summary.csv`
  - Cây `EXPLAIN` chi tiết tiêu biểu & bằng chứng loại bỏ shortcut sai: `benchmark/plans/t19_plan_matrix_highlights.json`
  - Raw từng lần lặp (sinh khi chạy runner/IT): `target/t19-query-plan-matrix/raw_explain_plans.json`, `raw_measurements.csv`, `target/t19-it-plans/it_explain_matrix.json`

---

## 1. Năm Ứng Viên SQL Được Đối Chiếu (100% Trùng Khớp Tập Kết Quả)

Mọi ứng viên được kiểm chứng tự động (cả trong runner Python lẫn `RecommendationQueryPlanMatrixIT`) trả về **cùng danh sách có thứ tự `(id, name, bio)`** trên toàn bộ ma trận, giữ nguyên incoming likes, loại self và tuyệt đối **không bỏ sót unseen profiles** ở lịch sử thưa:

| Mã | Mô tả chiến lược | Thay đổi schema / cache? |
|---|---|---|
| `Q0_phase1_full_entity_naive` | Baseline Phase 1 (`SELECT u.*`) + resume chỉ lọc `u.id > :afterId` (không đẩy cận dưới vào `swipes`) | Không |
| `Q1_t12_projection_sargable` | Truy vấn hiện tại sau T11–T12 (`SELECT u.id, u.name, u.bio` + `NOT EXISTS` có `s.target_id > :afterId` khi resume) | Không |
| `Q2_deferred_join_pk_only` | **Deferred Join (Late Row Lookup):** CTE `MATERIALIZED` chỉ chọn `u_id.id` để kích hoạt `Index Only Scan` trên `users_pkey`, sau đó mới `JOIN users` lấy `name, bio` cho đúng 21 ID thắng cuộc | Không |
| `Q3_left_join_anti` | Viết lại anti-join bằng `LEFT JOIN swipes s ON ... WHERE s.target_id IS NULL` (kèm `s.target_id > :afterId` khi resume) | Không |
| `Q4_except_all_deferred` | Phép hiệu tập khóa có thứ tự `EXCEPT ALL` trên `(id)` kết hợp tra ngược `users` cho 21 ID đầu | Không |

> **Bằng chứng bác bỏ shortcut `MAX(target_id)`:** Trên cả 3 mức lịch sử thưa (`H = 1.000, 5.000, 20.000`, mật độ quẹt 80% kèm 1 lượt swipe ở cuối bảng), truy vấn dùng `u.id > MAX(target_id)` nhảy vọt lên `id >= 29.996` và **làm mất toàn bộ hàng nghìn hồ sơ chưa xem ở đầu bảng** (`true_first_unseen_id = 5..6`). Do đó bị loại bỏ hoàn toàn theo tiêu chí hoàn thành T19.

---

## 2. Ma Trận `Shared Hit Blocks` & Median Execution Time (`ms`)

### 2.1. Nhánh `COLD` (`cursor = null` — mở phiên mới từ đầu)

| `H` | Hình thái lịch sử | ID trả về (`first..last`) | `Q0` (Phase 1 `u.*`) | `Q1` (T12 hiện tại) | `Q2` (Deferred PK Join) | `Q3` (`LEFT JOIN IS NULL`) | `Q4` (`EXCEPT ALL`) |
|---:|---|---|---:|---:|---:|---:|---:|
| `0` | `contiguous` / `sparse` | `2..22` | **8 blks** (`0.162 ms`) | **8 blks** (`0.180 ms`) | 71 blks (`0.286 ms`) | **8 blks** (`0.155 ms`) | 155 blks (`20.148 ms`) |
| `1.000` | `contiguous` | `1002..1022` | **41 blks** (`0.821 ms`) | **41 blks** (`0.771 ms`) | 77 blks (`0.783 ms`) | **41 blks** (`0.801 ms`) | 159 blks (`32.812 ms`) |
| `1.000` | `sparse` (80% dày) | `6..106` | **12 blks** (`0.298 ms`) | **12 blks** (`0.326 ms`) | 73 blks (`0.577 ms`) | **12 blks** (`0.318 ms`) | 160 blks (`25.144 ms`) |
| `5.000` | `contiguous` | `5002..5022` | 177 blks (`2.609 ms`) | 177 blks (`2.646 ms`) | **104 blks** (`2.467 ms`) | 177 blks (`2.655 ms`) | 175 blks (`36.125 ms`) |
| `5.000` | `sparse` (80% dày) | `6..106` | **11 blks** (`0.545 ms`) | **11 blks** (`0.644 ms`) | 72 blks (`0.985 ms`) | **11 blks** (`0.385 ms`) | 175 blks (`44.259 ms`) |
| `20.000` | `contiguous` | `20002..20022` | 698 blks (`12.779 ms`) | 698 blks (`12.431 ms`) | **202 blks (`10.139 ms`)** | 698 blks (`12.635 ms`) | 232 blks (`38.644 ms`) |
| `20.000` | `sparse` (80% dày) | `5..106` | **11 blks** (`0.544 ms`) | **11 blks** (`0.423 ms`) | 72 blks (`0.578 ms`) | **11 blks** (`0.416 ms`) | 233 blks (`42.976 ms`) |

### 2.2. Nhánh `RESUME` (`cursor != null` — tiếp tục phiên)

| `H` | Hình thái & vị trí `after_id` | ID trả về (`first..last`) | `Q0` (Naive `u.id > after`) | `Q1` (T12 Sargable) | `Q2` (Deferred PK Join) | `Q3` (`LEFT JOIN` Sargable) | `Q4` (`EXCEPT ALL`) |
|---:|---|---|---:|---:|---:|---:|---:|
| `0` | Page 2 (`after=21`) | `22..42` | **9 blks** (`0.177 ms`) | **9 blks** (`0.163 ms`) | 71 blks (`0.260 ms`) | **9 blks** (`0.206 ms`) | 155 blks (`20.523 ms`) |
| `1.000` | `contiguous` (`after=1021`) | `1022..1042` | 13 blks (`0.481 ms`) | **9 blks** (`0.337 ms`) | 71 blks (`0.420 ms`) | **9 blks** (`0.243 ms`) | 153 blks (`23.563 ms`) |
| `1.000` | `sparse` Page 2 (`after=101`) | `106..206` | 13 blks (`0.316 ms`) | **12 blks** (`0.288 ms`) | 72 blks (`0.419 ms`) | **12 blks** (`0.315 ms`) | 159 blks (`24.558 ms`) |
| `1.000` | `sparse` giữa dải (`after=625`) | `626..726` | 14 blks (`0.413 ms`) | **12 blks** (`0.314 ms`) | 73 blks (`0.451 ms`) | **12 blks** (`0.316 ms`) | 157 blks (`23.295 ms`) |
| `5.000` | `contiguous` (`after=5021`) | `5022..5042` | 29 blks (`1.291 ms`) | **9 blks** (`0.330 ms`) | 71 blks (`0.443 ms`) | **9 blks** (`0.245 ms`) | 142 blks (`21.762 ms`) |
| `5.000` | `sparse` Page 2 (`after=101`) | `106..206` | 12 blks (`0.727 ms`) | **12 blks** (`0.525 ms`) | 72 blks (`0.469 ms`) | **12 blks** (`0.290 ms`) | 175 blks (`31.425 ms`) |
| `5.000` | `sparse` giữa dải (`after=3125`) | `3126..3226` | 20 blks (`0.841 ms`) | **11 blks** (`0.426 ms`) | 72 blks (`0.652 ms`) | **11 blks** (`0.502 ms`) | 158 blks (`32.891 ms`) |
| `20.000` | `contiguous` (`after=20021`) | `20022..20042` | 85 blks (`4.346 ms`) | **8 blks (`0.296 ms`)** | 71 blks (`0.544 ms`) | **8 blks (`0.288 ms`)** | 101 blks (`10.721 ms`) |
| `20.000` | `sparse` Page 2 (`after=101`) | `106..206` | **13 blks** (`0.389 ms`) | **13 blks** (`0.341 ms`) | 73 blks (`0.834 ms`) | **13 blks** (`0.328 ms`) | 233 blks (`36.431 ms`) |
| `20.000` | `sparse` giữa dải (`after=12500`) | `12501..12601` | 51 blks (`2.835 ms`) | **13 blks (`0.380 ms`)** | 73 blks (`0.551 ms`) | **13 blks (`0.366 ms`)** | 161 blks (`21.265 ms`) |

---

## 3. Phân Tích Kế Hoạch Thực Thi & Shortlist Tối Ưu

1. **Giữ nguyên `Q1_t12_projection_sargable` làm truy vấn chính cho toàn bộ luồng `resume` và `cold` phổ thông (Ưu tiên #1 — Đã có trong `main`):**
   - Trên **mọi ô `resume`** (kể cả `H = 20.000` liên tục và `sparse` sâu giữa dải), `Q1` ổn định ở mức hằng số **8–13 blocks (`~0.16–0.43 ms`)**, giảm **87x số block đọc** so với cold-start `H = 20.000` (`698` → `8` blocks) và nhanh hơn **11–15 lần** so với naive resume `Q0` (`85` → `8` blocks ở contiguous; `51` → `13` blocks ở deep sparse).
   - Trên **lịch sử `sparse` ở cả `cold` lẫn `resume`**, nhờ các khe hở chưa quẹt nằm rải rác, `Limit (21)` dừng sớm chỉ sau **11–13 blocks** ở mọi mức `H <= 20.000`.
   - `Q3_left_join_anti` sinh ra **cùng cây thực thi `Merge Anti Join`** và cùng số block như `Q1`, nên không mang lại lợi ích thêm so với `NOT EXISTS` rõ nghĩa hiện tại.

2. **Ứng viên tối ưu SQL thuần cho Cold-Start `contiguous` lớn: `Q2_deferred_join_pk_only` (Ưu tiên #2 — Shortlist khi chỉ sửa SQL):**
   - Khi `H >= 5.000` liên tục ở đầu bảng và client gọi **cold-start** không có cursor, `Q2` chuyển nhánh quét ngoài từ `Index Scan[users_pkey]` sang **`Index Only Scan[users_pkey]` (`Heap Fetches = 0`)**, cắt giảm **71% số block đọc** ở `H = 20.000` (`698` → **202 blocks**, latency giảm ~19% từ `12.43 ms` xuống `10.14 ms`).
   - **Đánh đổi cần lưu ý:** Vì `Q2` thực hiện `Nested Loop` tra ngược 21 dòng thắng cuộc trên `users_pkey` (`~63` blocks), ở `H = 0`, `sparse` và `resume` nó đọc `71–73` blocks thay vì `8–13` blocks của `Q1`. Do đó **chỉ nên dùng `Q2` cho nhánh `cold` (hoặc giữ `Q1` cho `resume` và cân nhắc `Q2` riêng cho `findRecommendations` cold nếu workload thực tế bị chi phối bởi cold-start vùng đĩa lạnh)**.

3. **Hướng giải quyết triệt để gốc rễ `O(H_prefix)` của Cold-Start `contiguous` (Ưu tiên #3 — Cần task riêng ngoài scope T19):**
   - Kể cả với `Q2` (`Index Only Scan`), cold-start không có thông tin trạng thái vẫn phải duyệt qua `H` khóa B-tree liên tục ở đầu bảng (`202` blocks ở `H = 20.000`).
   - Để đưa cả cold-start `contiguous` từ `202–698` blocks về mức hằng số `~8–10` blocks mà **không bao giờ bỏ sót unseen profiles**, có 2 lựa chọn kiến trúc (cần quyết định ở task sau, không tự thêm trong T19):
     - **Lựa chọn A (Phía client / lưu phiên):** Client duy trì `{ pending, next_cursor }` qua các lần mở app (như `recommendation_resume_client.py` của T12) và quay vòng về cold-start chỉ khi `next_cursor == null`.
     - **Lựa chọn B (Watermark tiền tố liên tục phía server — `contiguous_swiped_floor_id`):** Khác hoàn toàn với `MAX(target_id)` (bị cấm vì làm mất khe hở), một cột watermark **chỉ nhích lên khi không còn bất kỳ ID chưa quẹt nào nhỏ hơn nó** sẽ bảo toàn 100% unseen profiles trong lịch sử thưa nhưng cho phép cả cold-start nhảy qua đoạn tiền tố đã quẹt kín.

4. **Loại bỏ vĩnh viễn `Q4_except_all_deferred` và `MAX(target_id)`:**
   - `Q4` buộc PostgreSQL tạo `SetOp` + `Sort` trên toàn bộ bảng (`155–233` blocks, `20–44 ms` ngay cả khi `H = 0`).
   - `MAX(target_id)` vi phạm tính đúng đắn trên mọi lịch sử thưa.

