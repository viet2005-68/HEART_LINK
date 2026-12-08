# T05 — Unicode password và phân loại lỗi auth

- Người phụ trách: Tài; kế hoạch 8h, ngày 1–2 tuần 1, bàn giao cuối ngày 2.
- Ngày kiểm chứng: 2026-12-08 (Asia/Saigon).
- Nhánh: `feat/t05-auth-validation`, tạo từ `main` tại `a1bc1e1a5f21b73f2e393b49266c83c3a840bdd6`.
- Commit code: `f91c3e4` (phân loại lỗi + unit/MockMvc regression), `1d35bde` (HTTP/PostgreSQL integration).

## Source đã có trên main

`RegisterRequest` và `LoginRequest` đã sử dụng `@MaxUtf8Bytes(72)`; register giữ policy tối thiểu 6 ký tự.
`AuthService` đã kiểm tra password trước BCrypt, không truncate hay tiền hash; validator từ chối UTF-16 surrogate không hợp lệ.
Các test đã có bao gồm Unicode, hash BCrypt của tài khoản seed Phase 1, email trùng và lỗi integrity khác.
Nhánh này giữ và xác nhận lại các cơ chế đó, bổ sung phần còn thiếu sau khi đọc source thực tế.

## Thay đổi trong nhánh

| File | Thay đổi |
|---|---|
| `src/main/java/com/example/heartlink/auth/AuthService.java` | Chỉ nhận email trùng khi Hibernate cung cấp constraint email trong allowlist và SQLSTATE `23505`; bỏ tìm chuỗi trong thông báo SQL, không chấp nhận SQLSTATE thiếu. Lỗi không xác định được truyền tiếp. |
| `src/test/java/com/example/heartlink/auth/AuthServiceTests.java` | Thêm regression cho constraint chính/legacy/schema-qualified, SQLSTATE khác hoặc thiếu và SQL text giả dạng tên constraint email. |
| `src/test/java/com/example/heartlink/auth/AuthHttpTests.java` | Thêm MockMvc regression bảo đảm SQL text không có metadata không bị biến thành HTTP 409. |
| `src/test/java/com/example/heartlink/auth/AuthUnicodeAndIntegrityIT.java` | Thêm ASCII/emoji 72–73 byte qua HTTP thật, unique constraint khác tên `uq_users_email_archive`, kiểm tra rollback user bị từ chối. |

Nếu driver chỉ trả thông báo SQL mà không có metadata Hibernate đủ tin cậy, lỗi được giữ nguyên thay vì suy đoán `EMAIL_TAKEN`.

## Môi trường và kết quả thật

Java 21, Maven 3.9.11, PostgreSQL **17.4** cục bộ, server HTTP cổng ngẫu nhiên.
Docker engine không sẵn sàng; chưa kiểm chứng lại trên PostgreSQL 16 của `docker-compose.test.yml`.
Cluster riêng được tạo trong `target/t05-postgres-data`, chỉ listen `127.0.0.1:55432`;
`heartlink_t05_it` và `heartlink_test` thuộc cluster disposable này. Cluster đã được dừng sau kiểm thử.

| Kiểm chứng | Kết quả |
|---|---|
| Hai regression mới trước khi sửa | 2 test thất bại đúng tại thiếu SQLSTATE và SQL message chứa tên constraint email |
| Toàn bộ unit/MockMvc sau sửa | 48 test đạt, 0 failure/error/skipped |
| Riêng auth/validator trong lần verify cuối | 23 test đạt (17 service + 4 MockMvc + 2 validator) |
| HTTP thật + PostgreSQL, `AuthUnicodeAndIntegrityIT` | 4 test đạt, 0 failure/error/skipped |
| Gate toàn dự án `mvn -B verify` | **48 unit + 29 integration = 77 test đạt**, 0 failure/error/skipped, BUILD SUCCESS |

Các XML cũ trong `target/surefire-reports` có thể còn từ lần chạy trước; tổng 77 ở trên lấy từ log lần verify này, không cộng toàn bộ XML tồn dư.

## Acceptance Criteria

| Trường hợp | Bằng chứng / kết quả |
|---|---|
| ASCII, Unicode 2/3/4 byte, hỗn hợp đúng 72 byte | MockMvc register 201, login 200; HTTP/PostgreSQL thật kiểm tra ASCII, tiếng Việt và emoji |
| 73+ byte trên register/login | 400 `VALIDATION_ERROR`; cả trường hợp có chung prefix 72 byte, không bị truncate |
| Mật khẩu sai | 401 `INVALID_CREDENTIALS`, gồm sai byte cuối của password 72 byte |
| Tài khoản Phase 1 | Hash BCrypt cố định từ seed vẫn đăng nhập 200 |
| Email trùng precheck / DB constraint sau precheck | 409 `EMAIL_TAKEN`; integration trigger tạo lỗi unique thật sau precheck |
| CHECK và unique constraint khác | HTTP thật trả 500, không chứa `EMAIL_TAKEN`, tên constraint hay password; user insert thất bại được rollback |
| SQL message chứa tên email nhưng không có metadata | Không map thành `EMAIL_TAKEN`; unit giữ nguyên exception, MockMvc truyền lỗi chưa được xử lý |
| Không lộ password/token | Test có sẵn kiểm tra DTO redaction, thông báo lỗi, app logger và response lỗi; không thêm logging trong nhánh này |

## Lệnh đã chạy

Chạy từ thư mục `heartlink` trên PowerShell:

```powershell
# Regression trước khi sửa: dự kiến thất bại và đã thất bại 2/2.
mvn -B '-Dtest=AuthServiceTests#emailConstraintClassificationRequiresExactMetadataAndUniqueSqlState+unstructuredSqlTextCannotImpersonateEmailConstraint' test

# Các test auth tập trung và toàn bộ unit tests.
mvn -B '-Dtest=AuthServiceTests,AuthHttpTests,MaxUtf8BytesValidatorTests' test
mvn -B test

# Test auth HTTP/PostgreSQL tập trung.
mvn -B '-Dtest=AuthServiceTests,AuthHttpTests,MaxUtf8BytesValidatorTests' '-Dit.test=AuthUnicodeAndIntegrityIT' verify

# Gate cuối, đã chạy đủ mọi *IT.
mvn -B verify
```

Để chạy lại trên môi trường chuẩn, dùng quy trình PostgreSQL disposable trong [testing.md](testing.md).
Các lệnh Maven không tự khởi động PostgreSQL. Lần kiểm chứng này dùng PostgreSQL 17.4 riêng vì Docker không hoạt động.

Log/artifact cục bộ (không commit dữ liệu runtime):

- `target/t05-regression-before.log`: hai regression thất bại trước khi sửa.
- `target/t05-unit-tests.log`: toàn bộ unit tests sau sửa.
- `target/t05-http-integration.log`: verify tập trung auth.
- `target/t05-full-verify.log`: gate cuối, BUILD SUCCESS lúc 21:55:00 +07:00, 36.313 giây.
- `target/surefire-reports/TEST-com.example.heartlink.auth.*.xml`: service và MockMvc reports.
- `target/failsafe-reports/TEST-com.example.heartlink.auth.AuthUnicodeAndIntegrityIT.xml`: HTTP integration report.

## Giới hạn bàn giao

Chưa tạo PR hoặc push nhánh; bàn giao bằng các commit và báo cáo này. Chưa chạy PostgreSQL 16/CI remote.
Không thay đổi DTO policy, production config, migration hoặc feature ngoài T05.
File kế hoạch đang untracked được giữ nguyên. Các test dùng repository mock được ghi rõ là MockMvc;
HTTP/PostgreSQL thật đã chạy riêng, không dùng mock database cho kết luận integration.
