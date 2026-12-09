# T18 — Tải hỗn hợp swipe, chat và hồ sơ

## Cách chạy lại

Chạy từ `heartlink/` với Java 21 trở lên, Python 3.11 trở lên và `psql` trên `PATH`. Trình chạy dùng PostgreSQL test riêng của repo tại `127.0.0.1:55432`, tạo một database tên ngẫu nhiên và chỉ dọn database đó. App và Actuator chỉ lắng nghe trên loopback.

```powershell
docker compose -f docker-compose.test.yml up -d --wait
.\mvnw.cmd -B verify
python benchmark/mixed_chat_capacity.py --jar target/heartlink-0.0.1-SNAPSHOT.jar --output target/t18-capacity-evidence
```

Thư mục đầu ra phải mới. `manifest.json` lưu phiên bản runtime, cấu hình và hash JAR. `trace.json` lưu danh sách request theo mốc thời gian. Mỗi file kết quả lưu HTTP status, error code, thời điểm bắt đầu, latency, ảnh chụp metrics và trạng thái hồi phục. `stress.json` lưu seed và các invariant của từng lượt kiểm chứng.

## Phương pháp

So hai cap `8` và `4` với cùng JAR, heap cố định 128–512 MiB, Hikari tối đa 10 theo metric runtime, timeout admission 250 ms và cùng dữ liệu PostgreSQL. Làm nóng mỗi process bằng một lượt mixed trước khi đo. Đảo thứ tự read-only và mixed giữa các lượt. Bộ hạn tốc T15 được tắt ở cả hai cấu hình để đo riêng admission. Chỉ thay cap trên tiến trình đo; không chỉnh pool.

Trace gồm 12 đợt cách nhau 200 ms, với 24 lượt swipe hai chiều, hai lượt đọc chat và hai lượt đọc hồ sơ trong mỗi đợt mixed. Read-only dùng đúng các mốc đọc của mixed. Trigger trong database thử nghiệm thêm 65 ms cho mỗi lần INSERT swipe để tạo tranh chấp có kiểm soát. Các số đo mô tả máy local và kịch bản đó. Chúng chưa xác lập capacity production hoặc tác động đối với traffic bật rate limiting.

Offered RPS dùng cửa sổ phát tải 2,4 giây. Admitted và successful RPS dùng thời gian từ lúc bắt đầu phát đến phản hồi cuối. Hai chỉ số lần lượt đếm request được admit và HTTP `201`. Báo riêng `SWIPE_ADMISSION_REJECTED` và `SWIPE_LOCK_TIMEOUT`. Lấy mẫu Actuator cho permit và Hikari active/pending/max. Dùng `pg_locks` để đo số phiên đang chờ và thời gian chờ dài nhất quan sát được. Sau mỗi lượt, tiếp tục lấy mẫu cho đến khi permit, Hikari active/pending và lock waiters cùng về 0.

## Kiểm chứng T17 dùng làm đầu vào

Ba lượt chạy trên PostgreSQL 16.8, mỗi lượt 1.000 cặp và 3.000 phản hồi HTTP `201`, gồm like hai chiều, cặp chung một user, cặp độc lập và request dùng lại cùng idempotency key. Mỗi lượt có đúng 2.000 swipe, 1.000 match, 2.000 thông báo và 2.000 key hoàn tất. Các truy vấn kiểm tra match hoặc thông báo thiếu, bản ghi trùng và bản ghi mồ côi đều trả 0.

Sau mỗi lượt, lỗi ghi thông báo do fixture gây ra trả `500`. PostgreSQL ghi nhận 0 swipe mới, match, thông báo hoặc key phía request lỗi. Gỡ fixture rồi thử lại với cùng key tạo đúng một match với hai thông báo và trả lại snapshot giống nhau khi replay.

## Kết quả và cấu hình

Đo ngày 09/12/2026 trên Windows 11, Ryzen 7 6800H, JDK 23 và PostgreSQL 16.8 native. Mỗi cap chạy ba cặp read-only/mixed. Mỗi lượt mixed nhận đủ 24 chat reads và 24 profile reads với HTTP `200` trong khi swipe bị giới hạn. Mỗi lượt cung cấp 288 swipe, tương đương 120 offered RPS.

| Cap | Swipe admitted / successful mỗi lượt | Successful RPS | Reject mỗi lượt | Chat p95 read-only → mixed theo cặp (ms) | Hikari active / pending cao nhất | Chờ khóa lâu nhất quan sát được |
|---:|---:|---:|---:|---|---:|---:|
| 8 | 161–165 / 161–165 | 64,80–65,61 | 123–127 | 32 → 31, 16 → 32, 31 → 31 | 8 / 0 | 67,38 ms |
| 4 | 83–86 / 83–86 | 33,84–35,06 | 202–205 | 32 → 32, 16 → 31, 32 → 16 | 4 / 0 | 60,14 ms |

Cả hai cap đạt mục tiêu chat p95 tối đa 2× read-only trong từng cặp đo. Cap 8 chạm đúng ngưỡng ở một lượt. Sáu lượt mixed đều không có pair-lock timeout. Sau mỗi lượt, permit, Hikari active/pending và bộ đếm chờ khóa trở về 0.

Giữ cap 8 và timeout 250 ms làm cấu hình đối chiếu T18. Với Hikari 10 trong kịch bản này, cap 8 xử lý gần gấp đôi số swipe thành công so với cap 4 và toàn bộ lượt đọc vẫn hoàn tất. Cap 4 để lại nhiều kết nối đọc hơn, với chi phí từ chối thêm 76–81 swipe mỗi lượt. Giữ cấu hình production hiện tại và đo lại trước khi dùng kết quả cho môi trường khác.

Full `verify` sau sửa T16 đạt 68 unit và 51 integration test. Tổng hợp có thể kiểm lại trong [t18_capacity_summary.json](../benchmark/plans/t18_capacity_summary.json). Raw request, trace và mẫu metrics của lần đo nằm trong `target/t18-capacity-evidence/`.
