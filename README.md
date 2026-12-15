# PVE Log Server

Nhận log trận PvE từ game qua HTTPS và lưu vào MongoDB (xem bằng Compass).

```
Game --HTTPS POST--> LogApiServer --> Packet (kiểm tra) --> LogStore --> MongoDB
```

## 1. Quy ước cho bên game

- `POST https://<tên-miền>:8443/api/v1/logs`
- Header: `Content-Type: application/json`, `X-API-Key: <key>`
- Mỗi request 1 gói, tối đa 1 MB. Gói Action gửi mỗi 30 frame; phần còn dư (dưới 30) gửi trước gói End.
- Body phải là **JSON chuẩn**: mọi tên trường có ngoặc kép, không có comment, không dư dấu phẩy.
- `user_id`, `match_id`: chuỗi 1-64 ký tự `a-z A-Z 0-9 _ -`. `match_id` phải khác nhau giữa các trận của 1 user.

Start:
```json
{"TypeMsg":"Start","user_id":"1235","match_id":"0987654321",
 "Data":{"Player":{"atk":10,"def":5,"speed":3,"jump":2},
         "Bot":{"atk":10,"def":5,"speed":3,"jump":2}}}
```

Action (`Data` là **mảng**; `Move` là `None`, `Left` hoặc `Right`; `Frame` không lặp):
```json
{"TypeMsg":"Action","user_id":"1235","match_id":"0987654321",
 "Data":[
   {"Frame":1,"Player":{"Action":"Bump","Move":"None"},"Bot":{"Action":"Bump","Move":"Left"}},
   {"Frame":2,"Player":{"Action":"Bump","Move":"Right"},"Bot":{"Action":"Bump","Move":"None"}}
 ]}
```

End:
```json
{"TypeMsg":"End","user_id":"1235","match_id":"0987654321",
 "Data":{"Player":{"score":10},"Bot":{"score":5}}}
```

| Phản hồi | Ý nghĩa | Game nên làm |
|---|---|---|
| 200 | MongoDB đã ghi | Xoá gói khỏi hàng đợi |
| 400 / 413 | Gói sai định dạng | Ghi log lỗi, không gửi lại y nguyên |
| 401 | Sai API key | Kiểm tra cấu hình |
| 503, timeout, mất mạng | Chưa chắc đã lưu | Gửi lại đúng gói đó (không bị trùng) |

## 2. Dữ liệu trong MongoDB (database `pve_logs`)

Mỗi trận là **1 collection** tên `match.<user_id>.<match_id>`, ví dụ `match.1235.0987654321`:

| `_id` | `TypeMsg` | Nội dung |
|---|---|---|
| `-1` | Start | `Data`: chỉ số của Player và Bot |
| số frame | Action | `Frame`, `Player`, `Bot` |
| `9223372036854775807` | End | `Data`: điểm của Player và Bot |

Mỗi document có thêm `user_id`, `match_id`, `receivedAt` (giờ UTC).
Trong Compass, mở collection của trận và Sort `{_id: 1}` để xem theo thứ tự Start, các frame, End.
Trận không có document End là trận chưa kết thúc hoặc gói End bị mất.
Gửi lại cùng frame thì nội dung mới ghi đè nội dung cũ.

### API đọc dữ liệu cho bên AI

Đặt `api.readKeys` trong `application.properties`. Hướng dẫn gửi cho bên AI: [API-AI.md](API-AI.md).

## 3. Cài đặt trên VPS

### Tài khoản MongoDB (chạy trong mongosh bằng tài khoản quản trị)

```js
use pve_logs
db.createUser({user: "pve_app", pwd: passwordPrompt(),
               roles: [{role: "readWrite", db: "pve_logs"}]})
```

Bật `security.authorization: enabled` trong `/etc/mongod.conf` (nhớ có tài khoản quản trị trước,
và cập nhật kết nối Compass). Không mở cổng 27017 ra Internet; Compass nên đi qua SSH tunnel.

### HTTPS

Cần một tên miền trỏ về VPS. Chứng chỉ tự ký thường bị game (ví dụ Unity) từ chối.

```bash
sudo certbot certonly --standalone -d TEN_MIEN        # cần mở cổng 80
sudo openssl pkcs12 -export -out /opt/pve-log-server/keystore.p12 \
  -inkey /etc/letsencrypt/live/TEN_MIEN/privkey.pem \
  -in /etc/letsencrypt/live/TEN_MIEN/fullchain.pem
```

Chứng chỉ Let's Encrypt hết hạn sau 90 ngày: sau mỗi lần gia hạn phải tạo lại `keystore.p12`
và khởi động lại dịch vụ. Muốn tự động hoàn toàn thì dùng Caddy làm reverse proxy
(`TEN_MIEN { reverse_proxy 127.0.0.1:8443 }`), để trống `tls.keystore` và đặt
`server.bindAddress=127.0.0.1`.

### Build và chạy (Java 17)

```bash
mvn clean package
sudo useradd --system --no-create-home pvelog
sudo mkdir -p /opt/pve-log-server
sudo cp target/pve-log-server-jar-with-dependencies.jar /opt/pve-log-server/pve-log-server.jar
sudo cp application.example.properties /opt/pve-log-server/application.properties
sudo nano /opt/pve-log-server/application.properties     # điền key, mật khẩu
sudo chown -R pvelog: /opt/pve-log-server
sudo chmod 600 /opt/pve-log-server/application.properties /opt/pve-log-server/keystore.p12
sudo cp deploy/pve-log-server.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now pve-log-server
journalctl -u pve-log-server -f
```

Mở cổng 8443 trên firewall.

## 4. Gửi thử

```bash
java test-client/SendTestMatch.java https://TEN_MIEN:8443 API_KEY
```

Kết quả đúng: 4 dòng `200`, trong Compass có collection `match.1235.test-...` gồm 47 document.

API key nằm trong bản game nên người chơi có thể trích ra được. Nó chỉ chặn rác thông thường,
không chứng minh được log là thật.
