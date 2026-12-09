# T20 — Read-Query Tuning Decision & Match List `OFFSET`/`COUNT` Plan Audit

- **Role / Owner:** Khang (T20 — Chốt read-query tuning và khảo sát match list)
- **Base Revision:** `main` @ `ddfb571` (sau T03, T04, T11, T12, T19)
- **Database Engine:** PostgreSQL `16.16` (`postgres:16-alpine`, Flyway `V1`..`V3` schema)
- **Measurement Environment Label:** `local_docker_probe` (theo hợp đồng T02: tách biệt với số đo phần cứng Kaggle; dùng để chứng minh cấu trúc cây kế hoạch `EXPLAIN (ANALYZE, BUFFERS)` và số `Shared Hit Blocks` tất định).

---

## 1. Quyết định chốt Recommendation Read-Query (Timebox 12h T19 + T20)

### 1.1 Đối chiếu trước – sau trên tập kết quả bất biến `(id, name, bio)`

Số liệu dưới đây trích từ ma trận 95 ô của T19 ([t19_plan_matrix_summary.csv](file:///d:/Voiceover/HeartLink_Phase2/Heart_Link/heartlink/benchmark/plans/t19_plan_matrix_summary.csv), snapshot 30.000 users, `LIMIT 21`, trung vị 7 lần chạy sau warm-up):

| Biến thể SQL | `cold, H=0` | `cold, H=20k, sparse` | `cold, H=20k, contiguous` | `resume, H=20k, contiguous` (`afterId=20020`) | `resume_deep_sparse, H=20k` (`afterId=15000`) | Quyết định T20 |
|---|---:|---:|---:|---:|---:|---|
| `Q0_t11_jpql_full_entity` (Phase 1 / trước T11: đọc full `User` gồm `email`, `password_hash`, `afterId IS NULL OR ...`) | `8` blk / `0.219 ms` | `12` blk / `0.264 ms` | `698` blk / `14.212 ms` | `13` blk / `0.331 ms` | `13` blk / `0.415 ms` | Đã thay thế ở T11/T12 |
| **`Q1_t12_projection_sargable` (T11 + T12 hiện hành trong `UserRepository`)** | **`8` blk / `0.180 ms`** | **`11` blk / `0.244 ms`** | **`698` blk / `12.432 ms`** | **`8` blk / `0.193 ms`** | **`12` blk / `0.425 ms`** | **CHỐT GIỮ LÀM PRODUCTION QUERY** |
| `Q2_deferred_join_pk_only` (anti-join trên `users_pkey` trước, `JOIN users` trễ cho 21 hàng) | `71` blk / `0.286 ms` *(+788% blk, +59% ms)* | `72` blk / `0.371 ms` *(+555% blk, +52% ms)* | `202` blk / `10.143 ms` *(-71% blk, -18% ms)* | `71` blk / `0.280 ms` *(+788% blk)* | `75` blk / `0.440 ms` *(+525% blk)* | **LOẠI** (vi phạm gate không regression cold ở `H=0` và `sparse`) |
| `Q3_not_in_subquery` (`u.id NOT IN (...)`) | `8` blk / `0.287 ms` | `462` blk / `5.573 ms` | `677` blk / `16.433 ms` | `191` blk / `4.331 ms` | `462` blk / `5.565 ms` | **LOẠI** (`Hashed Subplan` O(H) trên mọi trang resume) |
| `Q4_except_antijoin` (`EXCEPT` + `JOIN users`) | `1027` blk / `17.619 ms` | `1162` blk / `25.875 ms` | `1162` blk / `24.812 ms` | `444` blk / `9.051 ms` | `617` blk / `14.086 ms` | **LOẠI** (`Seq Scan` toàn bảng) |

### 1.2 Kết quả âm (Negative Result) được báo cáo minh bạch

Đúng ràng buộc **"Dừng thử recommendation sau tổng 12h T19+T20; không giấu kết quả âm"**:

1. **Cold-start không có cursor trên lịch sử swipe liên tục từ đầu bảng (`cold, H=20.000, contiguous`):**
   - Trong không gian **thuần SQL không đổi schema/state**, mọi truy vấn trả đúng `ORDER BY u.id ASC LIMIT 21` mà không bỏ sót unseen profiles đều bắt buộc chứng minh `20.000` ID đầu tiên đã tồn tại trong `swipes(swiper_id, target_id)`. Do đó chi phí quét tiền tố `O(H_prefix)` (`698` blocks / `~12.4 ms` ở `Q1`, hoặc `202` blocks / `~10.1 ms` ở `Q2`) **không thể triệt tiêu xuống `O(limit)` chỉ bằng viết lại SQL**.
   - Ứng viên `Q2` (deferred PK join) giảm heap blocks ở `H=20.000 contiguous` (`698 -> 202`), nhưng lại làm **regression cold-start ở `H=0` (`8 -> 71` blocks, `+59%` latency) và toàn bộ lịch sử `sparse` (`11 -> 72` blocks, `+52%` latency)** do phát sinh 21 lần tra B-tree `users_pkey` độc lập, đồng thời chỉ cải thiện `18%` thời gian ở `H=20.000 contiguous`. Vì vậy `Q2` **không được tích hợp** để bảo toàn tiêu chí *không regression cold quá gate*.
   - Cũng **không thêm covering index** `users(id) INCLUDE (name, bio)`: cột `bio` có kiểu `TEXT` không giới hạn độ dài, đưa vào payload lá B-tree sẽ làm phình kích thước PK/index, tăng write amplification khi cập nhật hồ sơ và nguy cơ vượt ngưỡng `IndexTupleSize`, trong khi vẫn không bỏ được `20.000` phép dò anti-join trên `uq_swipe_pair`.
2. **Phần đã giải quyết triệt để và Residual Backlog cho Recommendation:**
   - **Đã đạt:** Narrow projection `(id, name, bio)` + sargable cursor seek `u.id > :afterId` (`Q1`) loại bỏ hoàn toàn đọc `email`/`password_hash` và đưa mọi trang `resume` về **`8–12` blocks (`0.16–0.43 ms`)** — giảm **87× buffer blocks** và **~64× latency** so với cold-start `H=20.000 contiguous`.
   - **Residual Backlog (ngoài scope T20):** Nếu sản phẩm yêu cầu cả request mở app mới (không gửi `cursor`) của power-user `H >= 20.000` liên tục cũng đạt `< 1 ms`, cần bổ sung cột/bảng trạng thái `users.contiguous_swiped_floor_id` (watermark số nguyên nhỏ nhất mà mọi `target_id <= watermark` đã được user swipe, cập nhật bất đồng bộ hoặc khi swipe) để biến cold-start thành `u.id > :watermark` mà không bao giờ bỏ sót unseen IDs ở lịch sử thưa.

---

## 2. Tối ưu `MatchService.listActive` và Khảo sát `OFFSET`/`COUNT` (`GET /api/v1/matches`)

### 2.1 Phát hiện nút thắt ở truy vấn Phase 1 (`M0_phase1_or_join_fetch`)

Trước T20, `MatchService.listActive` thực thi 2 câu JPQL qua `EntityManager`:

1. **Page query (`M0`):**
   ```sql
   SELECT m.*, ua.*, ub.*
   FROM matches m
   JOIN users ua ON ua.id = m.user_a_id
   JOIN users ub ON ub.id = m.user_b_id
   WHERE (m.user_a_id = :uid OR m.user_b_id = :uid)
     AND m.status = 'ACTIVE'
   ORDER BY m.created_at DESC, m.id DESC
   LIMIT :limit OFFSET :offset
   ```
   - Nạp **toàn bộ 2 thực thể `User` (`userA` và `userB`, gồm cả `email`, `password_hash`)** cho **mọi hàng match active của user trước khi `ORDER BY ... LIMIT :limit OFFSET :offset`**, sau đó ở tầng Java mới vứt bỏ nửa thuộc về chính caller.
   - **Planner cliff nghiêm trọng từ `M >= 200`:** Trên snapshot `15.000` users / `26.125` matches, khi user có `M = 200` hoặc `M = 2.000` active matches, bộ tối ưu PostgreSQL ước lượng `2 x M` phép tra PK quá đắt nên chuyển sang **2 phép `Hash Join -> Seq Scan on users` toàn bảng**, đọc **`806–828` Shared Hit Blocks (`13.5–29.6 ms`)** chỉ để trả về 20 dòng!
2. **Count query (`M0`):** `WHERE (user_a_id = :uid OR user_b_id = :uid) AND status = 'ACTIVE'` buộc dùng `BitmapOr -> Bitmap Heap Scan(matches)` (`32` blocks ở `M = 2.000`) và vẫn chạy câu `LIST` ngay cả khi `total == 0` hoặc `offset >= total`.

### 2.2 Truy vấn tích hợp trong T20 (`M1_t20_disjoint_late_proj`) — Không cần migration mới

Vì migration `V2__audit_and_add_pair_self_checks.sql` đã cưỡng bức bất biến `chk_matches_canonical_pair CHECK (user_a_id < user_b_id)`, hai nhánh `{user_a_id = :uid}` và `{user_b_id = :uid}` **rời nhau tuyệt đối (mutually disjoint)**. T20 cập nhật [MatchRepository.java](file:///d:/Voiceover/HeartLink_Phase2/Heart_Link/heartlink/src/main/java/com/example/heartlink/repository/MatchRepository.java) và [MatchService.java](file:///d:/Voiceover/HeartLink_Phase2/Heart_Link/heartlink/src/main/java/com/example/heartlink/match/MatchService.java):

1. **`countActiveByUserId` (2 `Index Only Scan` rời nhau trên index `V1` có sẵn):**
   ```sql
   SELECT (SELECT COUNT(*) FROM matches WHERE user_a_id = :userId AND status = 'ACTIVE')
        + (SELECT COUNT(*) FROM matches WHERE user_b_id = :userId AND status = 'ACTIVE')
   ```
   Tận dụng trực tiếp `idx_matches_user_a_status_created` và `idx_matches_user_b_status_created` với `Heap Fetches = 0`.
2. **Short-circuit khi `total == 0 || offset >= total`:** Trả ngay `MatchPageResponse(List.of(), limit, offset, total)` mà không gửi câu truy vấn trang xuống PostgreSQL (`0` blocks cho bước `LIST`).
3. **`findActivePageByUserId` (Disjoint `UNION ALL` + cắt `ORDER BY created_at DESC, id DESC LIMIT/OFFSET` trước khi `JOIN` đúng 1 lần bảng `users` lấy `(id, name, bio)` của partner):**
   - Loại bỏ hoàn toàn `Seq Scan on users`, không bao giờ đọc `email`/`password_hash`, không tải lại `User` của caller, và giữ nguyên 100% thứ tự tie-breaker `(created_at DESC, id DESC)` lẫn schema API `MatchPageResponse`.

### 2.3 Bảng số đo thực tế `OFFSET`/`COUNT` (`local_docker_probe`, 15.000 users / 26.125 matches, trung vị 5 reps)

Dữ liệu đầy đủ lưu tại [t20_match_audit_summary.csv](file:///d:/Voiceover/HeartLink_Phase2/Heart_Link/heartlink/benchmark/plans/t20_match_audit_summary.csv) và [t20_match_audit_highlights.json](file:///d:/Voiceover/HeartLink_Phase2/Heart_Link/heartlink/benchmark/plans/t20_match_audit_highlights.json) (sinh từ [match_and_read_tuning_audit.py](file:///d:/Voiceover/HeartLink_Phase2/Heart_Link/heartlink/benchmark/match_and_read_tuning_audit.py)):

| Loại | `M` (Active) | `OFFSET` | `M0` Trước T20 (Blocks / Median ms / Plan) | `M1` Sau T20 (Blocks / Median ms / Plan) | Cải thiện (`M0 -> M1`) | `M2` Index Backlog Probe (Blocks / Median ms) |
|---|---:|---:|---|---|---|---:|
| `COUNT` | `0` | — | `7` blk / `0.112 ms` (`BitmapOr + Heap`) | **`7` blk / `0.124 ms`** (`2x Index Only Scan`) | `Heap Fetches = 0` | — |
| `LIST` | `0` | `0` | `13` blk / `0.178 ms` (`BitmapOr + NL`) | **`0` blk / `0.000 ms`** (`Short-circuit total == 0`) | **-100% blocks** | — |
| `COUNT` | `20` | — | `8` blk / `0.113 ms` (`BitmapOr + Heap`) | **`9` blk / `0.160 ms`** (`2x Index Only Scan`) | `Heap Fetches = 0` | — |
| `LIST` | `20` | `0` | `134` blk / `0.355 ms` (`2x Index Scan users_pkey`) | **`75` blk / `0.248 ms`** (`1x partner PK probe`) | **-44.0% blk, 1.43× nhanh hơn** | — |
| `LIST` | `20` | `20` | `134` blk / `0.278 ms` | **`0` blk / `0.000 ms`** (`Short-circuit offset >= total`) | **-100% blocks** | — |
| `COUNT` | `200` | — | `10` blk / `0.153 ms` (`BitmapOr + Heap`) | **`10` blk / `0.193 ms`** (`2x Index Only Scan`) | `Heap Fetches = 0` | — |
| `LIST` | `200` | `0` | `806` blk / `13.487 ms` (**`2x Seq Scan(users)`**) | **`77` blk / `0.358 ms`** (`Append + Sort + 20 PK`) | **-90.4% blk, 37.7× nhanh hơn** | — |
| `LIST` | `200` | `100` | `806` blk / `16.235 ms` (**`2x Seq Scan(users)`**) | **`77` blk / `0.424 ms`** | **-90.4% blk, 38.3× nhanh hơn** | — |
| `LIST` | `200` | `180` | `806` blk / `15.710 ms` (**`2x Seq Scan(users)`**) | **`77` blk / `0.445 ms`** | **-90.4% blk, 35.3× nhanh hơn** | — |
| `COUNT` | `2000` | — | `32` blk / `0.887 ms` (`BitmapOr + Heap`) | **`14` blk / `0.599 ms`** (`2x Index Only Scan`) | **-56.3% blk, 1.48× nhanh hơn** | — |
| `LIST` | `2000` | `0` | `828` blk / `22.314 ms` (**`2x Seq Scan(users)`**) | **`99` blk / `1.339 ms`** (`Append + Sort + 20 PK`) | **-88.0% blk, 16.7× nhanh hơn** | `70` blk / `0.343 ms` |
| `LIST` | `2000` | `100` | `828` blk / `19.599 ms` (**`2x Seq Scan(users)`**) | **`99` blk / `1.415 ms`** | **-88.0% blk, 13.9× nhanh hơn** | `70` blk / `0.396 ms` |
| `LIST` | `2000` | `500` | `828` blk / `19.851 ms` (**`2x Seq Scan(users)`**) | **`99` blk / `1.868 ms`** | **-88.0% blk, 10.6× nhanh hơn** | `73` blk / `0.562 ms` |
| `LIST` | `2000` | `1000` | `828` blk / `22.903 ms` (**`2x Seq Scan(users)`**) | **`99` blk / `2.081 ms`** | **-88.0% blk, 11.0× nhanh hơn** | `76` blk / `0.709 ms` |
| `LIST` | `2000` | `1980` | `828` blk / `29.591 ms` (**`2x Seq Scan(users)`**) | **`99` blk / `2.084 ms`** | **-88.0% blk, 14.2× nhanh hơn** | `84` blk / `1.198 ms` |

---

## 3. Residual Costs & Index Backlog

### 3.1 Tại sao T20 không thêm migration index `V4` ngay lúc này

1. Trên schema `V1..V3` hiện có, `M1` đã loại bỏ hoàn toàn lỗi `2x Seq Scan(users)` và giảm chi phí `LIST` từ **`806–828` blocks (`13.5–29.6 ms`) xuống `77–99` blocks (`0.36–2.08 ms`)**, đồng thời giảm `COUNT` ở `M=2.000` từ `32 -> 14` blocks qua `Index Only Scan`.
2. Index hiện tại `idx_matches_user_a_status_created (user_a_id, status, created_at)` và `idx_matches_user_b_status_created (user_b_id, status, created_at)` chưa chứa cột tie-breaker `id` và `partner_id`, nên `M1` vẫn phải đọc `~39` heap/index blocks của `matches` và thực hiện `top-N heapsort` `M` hàng của user trước khi lấy `20` hàng. Ở quy mô thực tế của ứng dụng hẹn hò (`M <= 2.000` active matches/user), `99` blocks / `1.34–2.08 ms` nằm rất sâu dưới ngân sách SLA nên **chưa đủ ngưỡng bắt buộc phải gánh thêm write overhead / migration churn trong Phase 2**.

### 3.2 Đặc tả Index Backlog & Keyset Backlog (đã chứng minh bằng `EXPLAIN` `M2`)

Khi quy mô sản phẩm xuất hiện tài khoản có `M >= 5.000` active matches hoặc tần suất polling `GET /api/v1/matches` cao:

1. **Index Backlog `M2` (thay thế cặp index `V1` trên `matches`, không thêm index dư thừa):**
   ```sql
   CREATE INDEX CONCURRENTLY idx_matches_user_a_status_created_id_inc_b
       ON matches (user_a_id, status, created_at DESC, id DESC) INCLUDE (user_b_id);
   CREATE INDEX CONCURRENTLY idx_matches_user_b_status_created_id_inc_a
       ON matches (user_b_id, status, created_at DESC, id DESC) INCLUDE (user_a_id);
   -- Sau đó DROP idx_matches_user_a_status_created và idx_matches_user_b_status_created (cập nhật đồng bộ kiểm tra index snapshot T04).
   ```
   - **Bằng chứng `EXPLAIN` (`M2` ở `M = 2.000`, `OFFSET 0`):** Kế hoạch chuyển thành `Merge Append -> Limit -> Index Only Scan` (`Heap Fetches = 0`, **không còn node `Sort`**), giảm thêm chi phí `OFFSET 0` từ **`99` blocks / `1.339 ms` xuống `70` blocks / `0.343 ms`** (trong đó `60` blocks là 20 phép tra B-tree `users_pkey` bắt buộc để lấy `name, bio` của 20 đối tác, và chỉ `10` blocks thuộc bảng `matches`).
2. **Residual Cost của `OFFSET` + `COUNT(*)` trên mỗi request:**
   - Ngay cả khi có covering index `M2`, phân trang `OFFSET` vẫn tăng tuyến tính theo độ sâu trang (`70 -> 73 -> 76 -> 84` blocks; `0.343 -> 0.562 -> 0.709 -> 1.198 ms` khi `OFFSET` tăng từ `0 -> 1.980`) vì `Merge Append` phải đọc và bỏ qua `offset` bản ghi, cộng thêm `O(M)` lá index cho câu `COUNT(*)` trả trường `total`.
   - Để đưa trang sâu của `GET /api/v1/matches` về `O(limit)` hằng số tuyệt đối (tùy chọn Phase 3, không bắt buộc ở Phase 2), cần kết hợp index `M2` với cursor keyset `(created_at < :afterCreatedAt OR (created_at = :afterCreatedAt AND id < :afterId))` trên từng nhánh `UNION ALL` và tách/bỏ `total` khỏi các trang tiếp theo.

---

## 4. Kiểm thử hồi quy đã bổ sung

- [MatchServiceTests.java](file:///d:/Voiceover/HeartLink_Phase2/Heart_Link/heartlink/src/test/java/com/example/heartlink/match/MatchServiceTests.java): Kiểm thử đơn vị xác nhận short-circuit khi `total == 0` và `offset >= total` (không gọi `findActivePageByUserId`), ánh xạ `ActiveMatchProjection -> MatchResponse`, và mã lỗi `400 INVALID_OFFSET` / `401 USER_NOT_FOUND`.
- [MatchAndRecommendationReadTuningIT.java](file:///d:/Voiceover/HeartLink_Phase2/Heart_Link/heartlink/src/test/java/com/example/heartlink/match/MatchAndRecommendationReadTuningIT.java): Kiểm thử tích hợp trên DB độc lập `heartlink_t20_it` đối chiếu 100% kết quả (`total`, thứ tự tie-breaker `created_at DESC, id DESC` khi trùng timestamp, trộn vai trò `user_a`/`user_b`, loại `CANCELLED`, trang cuối/vượt `total`) giữa `MatchService.listActive` (`M1`) và câu JPQL Phase 1 (`M0`), dùng Hibernate `StatementInspector` khẳng định SQL không bao giờ đọc `email`/`password_hash`, đồng thời kiểm tra hồi quy đồng nhất dữ liệu giữa trang cold không cursor và chuỗi trang cursor `resume` của `RecommendationService`.
