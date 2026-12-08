# T10 — Swipe concurrency và rollback

- WBS owner: Pháp; task làm trên nhánh `test/t10-swipe-concurrency-invariants`.
- Nghiệm thu trên nhánh T10 sau khi tích hợp `main` tại `faf6846`, gồm T09 tại `a3a4ff0`.
- Phạm vi gồm PostgreSQL integration tests và báo cáo.

## Các invariant được kiểm tra

- Like hai chiều tạo đúng một match. Với hai cặp độc lập hoặc hai cặp có chung người dùng, mỗi cặp có một match và một thông báo cho mỗi thành viên.
- Hai request `like` và `pass` cùng hướng chạy đồng thời trả `201` và `409 ALREADY_SWIPED`. Action lưu trong PostgreSQL đúng với request trả `201`.
- Lỗi ghi match hoặc thông báo rollback lượt swipe mới. Sau khi bỏ constraint gây lỗi, truy vấn `pg_locks` xác nhận khóa đã được giải phóng và retry tạo đúng một match với hai thông báo.
- Khi A–B giữ khóa, A–C vẫn ghi được và B–A trả `503 SWIPE_LOCK_TIMEOUT`. Sau rollback, B–A thử lại thành công.
- Unit test của T09 kiểm tra mã khóa ổn định và ID 64 bit. `PairLockCollisionIT` buộc hai cặp dùng cùng mã khóa tại bước tính key để tái hiện va chạm trên PostgreSQL. Cặp chờ timeout, sau đó chạy lại thành công và tạo một match riêng. Fixture mô phỏng va chạm; xác suất va chạm tự nhiên của SHA-256 rút gọn nằm ngoài phép đo.

## Bằng chứng trước T09

Ba lượt `Phase1ApiIT` ban đầu tại `a1bc1e1` đạt 12 test mỗi lượt với PostgreSQL 17.4. Các lượt đó dùng phiên bản khóa dòng user của Phase 1 và được giữ làm mốc đối chiếu.

## Nghiệm thu sau T09

Chạy trên PostgreSQL 16.8 test riêng tại `127.0.0.1:55432` và JDK 23 (biên dịch cho Java 21). Dừng PostgreSQL test sau lượt cuối.

```powershell
.\mvnw.cmd -B verify
.\mvnw.cmd -B '-Dit.test=Phase1ApiIT,PairLockCollisionIT' failsafe:integration-test failsafe:verify
```

| Lượt chạy | Kết quả | Log local |
|---|---|---|
| Full `verify` | 46 unit + 36 integration test đạt | `target/t10-pair-lock-verify.log` |
| Chạy lặp lần 2 | 16 integration test đạt | `target/t10-pair-lock-run-2.log` |
| Chạy lặp lần 3 | 16 integration test đạt | `target/t10-pair-lock-run-3.log` |

Cả ba lượt đều `BUILD SUCCESS`, với 0 test lỗi, thất bại hoặc bị bỏ qua. `Phase1ApiIT.java` đối chiếu invariant trên dữ liệu thực bằng SQL; `PairLockCollisionIT.java` kiểm tra hai cặp dùng chung mã khóa trong fixture.
