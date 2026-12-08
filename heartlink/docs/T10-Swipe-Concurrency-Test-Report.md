# T10 — Swipe concurrency và rollback

- WBS owner: Pháp; task làm trên nhánh `test/t10-swipe-concurrency-invariants`.
- Base: `main` tại `a1bc1e1a5f21b73f2e393b49266c83c3a840bdd6`.
- Scope chỉ bổ sung PostgreSQL integration tests và report; không đổi production service.

## Xác minh source trước khi làm

`main` đã có concurrency tests cho reciprocal likes (một match, hai notification), duplicate swipe (201/409), lỗi insert match rollback và lỗi notification rollback. `SwipeService` vẫn khóa hai user row theo ID tăng dần bằng `UserRepository.findByIdForUpdate`; chưa có `PairLockRepository`/advisory transaction lock.

Bổ sung vào `src/test/java/com/example/heartlink/Phase1ApiIT.java`:

- Hai cặp độc lập chạy đồng thời: mỗi cặp đúng một match; tổng bốn swipe và bốn notification.
- Hai cặp cùng một user trung tâm chạy đồng thời: mỗi cạnh tạo đúng một match; tổng bốn swipe và bốn notification.
- Các test hiện hữu tiếp tục kiểm tra chiều reciprocal, duplicate, match/notification fault và rollback.

## Kiểm thử đã chạy

Tạo PostgreSQL 17.4 disposable riêng tại `target/t10-postgres-data`, listen trên `127.0.0.1:55432`; tạo database test `heartlink_test`. Sau ba lượt test, cluster đã được dừng. Docker engine không khả dụng.

Đã chạy ba lượt:

```powershell
mvn -B '-Dit.test=Phase1ApiIT' failsafe:integration-test failsafe:verify
```

Mỗi lượt: **12 tests, 0 failures, 0 errors, 0 skipped; BUILD SUCCESS**. Đọc lại SQL counts sau mỗi kịch bản concurrency; các assertion về swipe/match/notification đạt. Timeout mỗi future là 15 giây; barrier chờ tối đa 5 giây.

## Phụ thuộc và phần cần xác nhận sau

T10 phụ thuộc T09. Vì nhánh được yêu cầu tạo từ `main`, mà `main` hiện chưa có T09, các lượt trên chỉ chứng minh invariants với row-lock implementation đang có. Chúng chưa kiểm tra canonical advisory-lock key, key collision, timeout của advisory lock hoặc khác biệt concurrency khi triển khai PairLockRepository.

Sau khi T09 được tích hợp, cần chạy lại `Phase1ApiIT` trên nhánh có pair lock, bổ sung assertion/fixture trực tiếp cho cùng key A–B/B–A, shared user và cặp độc lập, rồi đối chiếu số liệu DB. T10 hiện bàn giao suite regression có thể tích hợp, không tuyên bố pair lock T09 đã được nghiệm thu.

## Artifact

- `src/test/java/com/example/heartlink/Phase1ApiIT.java`
- Báo cáo này
- Log: `target/t10-integration.log`, `target/t10-integration-run-2.log`, `target/t10-integration-run-3.log` (local, không commit)
