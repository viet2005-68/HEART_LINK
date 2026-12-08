# T06 — Cấu hình secret và OpenAPI

- Owner: Tài; nhánh `feat/t06-secure-config-openapi`, tách từ `main` `a1bc1e1`.
- Scope: validate JWT config, release env, Compose, `.env.example`, OpenAPI và test liên quan.

## Thay đổi

- `JwtProperties` fail-fast nếu secret thiếu/ngắn hơn 32 UTF-8 bytes hoặc expiration không dương.
- Release properties dùng empty default cho DB/JWT env để startup dừng tại validation thay vì sử dụng credential dự phòng.
- Compose chuyển sang release profile, lấy giá trị từ `.env`, bind PostgreSQL vào `127.0.0.1` và bỏ credentials mặc định trong YAML.
- `.env.example` chỉ có placeholder; `.env` đã được xác nhận ignore bởi Git.
- OpenAPI bổ sung GET/PATCH `/api/v1/users/me`, schema response có `created_at`, sửa `MatchPage` từ `createdAt` thành `created_at`.
- Thêm `JwtPropertiesTests` cho thiếu/short UTF-8 secret, đủ byte và expiration không hợp lệ.

## Xác minh

- `mvn -B '-Dtest=JwtPropertiesTests,DatabaseEnvironmentSafetyTests,JwtServiceTests' test`: 10 test đạt, không lỗi/bỏ qua.
- PyYAML load `openapi.yaml` và assertion endpoint/schema: đạt.
- `docker compose config` với env probe đầy đủ: Compose CLI hiện có resolve `env_file` và in ra DB/JWT secrets trong output; lệnh `--no-env-resolution` không được phiên bản Compose cài đặt hỗ trợ. Vì vậy chưa thể xác nhận tiêu chí “config không in secret” bằng CLI hiện tại. Không lưu env probe trong repo.
- Không chạy ứng dụng production hoặc kết nối DB thật. Kiểm tra thiếu/đủ secret được thực hiện ở mức validation properties; chưa chạy full Spring startup theo release profile.
- Full suite chưa chạy; integration DB service không được kiểm tra trong task này.

## Lệnh đã chạy

```powershell
mvn -B '-Dtest=JwtPropertiesTests,DatabaseEnvironmentSafetyTests,JwtServiceTests' test
docker compose -f heartlink/docker-compose.yml config
```

OpenAPI được parse bằng PyYAML cùng assertion tự động cho path và field.
