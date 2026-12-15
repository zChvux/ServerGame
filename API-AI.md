# API lấy dữ liệu trận đấu

Địa chỉ: `https://103.77.208.216:8443`. Chỉ đọc. Mọi request cần header `X-API-Key: <key đọc>`.
Chứng chỉ là tự ký nên cần file `server.crt` (xin người quản trị server).

## Danh sách trận

`GET /api/v1/matches?from=2026-12-01&to=2026-12-31&limit=100&offset=0`

Tham số đều tuỳ chọn. `limit` tối đa 1000. `from` tính cả ngày đó, `to` **không** tính ngày đó, theo giờ UTC.
Trận cũ đứng trước.

```json
{"total": 1, "limit": 100, "offset": 0, "items": [
  {"user_id": "1235", "match_id": "0987654321", "received_at": "2026-12-15T02:00:00Z",
   "frame_count": 45, "finished": true,
   "start": {"Player": {"atk": 10, "def": 5, "speed": 3, "jump": 2},
             "Bot": {"atk": 10, "def": 5, "speed": 3, "jump": 2}},
   "end": {"Player": {"score": 10}, "Bot": {"score": 5}}}
]}
```

`finished: false` nghĩa là chưa nhận được gói End.

## Một trận

`GET /api/v1/matches/{user_id}/{match_id}`

```json
{"user_id": "1235", "match_id": "0987654321", "start": {}, "end": {},
 "frames": [{"Frame": 1,
             "Player": {"Action": "Bump", "Move": "None"},
             "Bot": {"Action": "Bump", "Move": "Left"}}]}
```

`start`, `end` có cấu trúc như trên, hoặc `null` nếu chưa nhận được. `frames` xếp theo số frame.

## Ví dụ Python (`pip install requests`)

```python
import requests

BASE = "https://103.77.208.216:8443/api/v1"
s = requests.Session()
s.headers["X-API-Key"] = "KEY_DOC"

def get(path, **params):
    r = s.get(BASE + path, params=params, verify="server.crt", timeout=60)
    r.raise_for_status()
    return r.json()

offset = 0
while True:
    page = get("/matches", limit=100, offset=offset)
    for m in page["items"]:
        if m["finished"]:
            match = get(f"/matches/{m['user_id']}/{m['match_id']}")
            print(m["match_id"], len(match["frames"]))
    offset += len(page["items"])
    if not page["items"] or offset >= page["total"]:
        break
```

Lỗi trả về dạng `{"status":"ERROR","message":"..."}`: 400 sai tham số, 401 sai key, 404 không có trận, 503 thử lại sau.
