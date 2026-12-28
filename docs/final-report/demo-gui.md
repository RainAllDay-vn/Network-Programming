# Kịch bản demo GUI: 18/18 chức năng, 30 điểm, khoảng 22 phút

| Máy | Chạy gì | Người thao tác |
|---|---|---|
| **Máy A** | Server GUI | Người 1, kiêm thuyết minh phía server |
| **Máy B** | 2 client GUI: **alice** (trưởng nhóm) và **bob** (thành viên) | Người 2 |

Kết quả của mọi thao tác trên client hiện ở tab **Notifications**, không có popup:

- Kết quả và lỗi của lệnh mình vừa bấm nằm ở **đầu** danh sách.
- Thông báo server đẩy về (`[NOTIFICATION]`) nằm ở **cuối** danh sách.
- Bấm **Clear** trước mỗi phần để giáo viên dễ nhìn.

**Màn hình chia đôi:** nửa trên là GUI, nửa dưới là log gốc đầy đủ của chương trình, mỗi gói tin qua socket là một dòng.

| Trong log | Nghĩa |
|---|---|
| `[TX ->]` / `[RX <-]` | Gửi đi / nhận về |
| `[conn#1 ... user=alice]` | Kết nối nào, của ai |
| `type=0x00 json=...` | Gói điều khiển: `REQUEST` là yêu cầu, `RESPONSE` là trả lời (có `error` nếu bị từ chối), `EVENT` là thông báo server tự đẩy |
| `type=0x01 transferId=... offset=... chunkLen=...` | Một chunk dữ liệu file |

**Cách chứng minh chương trình chạy thật:** sau mỗi lần bấm nút, chỉ vào log client (`[TX ->]`), rồi log server trên máy A (`[RX <-]`). Hai dòng có cùng `reqId` và `cmd`.

---

## 1. Chuẩn bị (làm xong trước giờ demo)

### Cả hai máy

Cần JDK 21, Maven và macOS hoặc Linux. Trên Windows hãy chạy trong WSL, vì script `.sh` không chạy được trực tiếp.

```bash
git switch main && git pull
mvn -q compile
```

### Máy A: server

```bash
rm -rf ~/netprog-demo/storage      # xóa dữ liệu tập dượt để ID bắt đầu lại từ 1
./demo/run-split.sh server
```

Chạy trong ứng dụng Terminal, không chạy trong terminal của VS Code, để cửa sổ tự xếp chỗ. Script đã đặt sẵn các cờ sau:

- `--max-upload-bytes`: nâng giới hạn lên 1 GiB. Mặc định là 100 MiB, nếu thiếu cờ này thì file 200 MiB sẽ bị từ chối.
- `--chunk-delay-ms 2`: làm chậm mỗi chunk 2 ms để kịp nhìn thanh tiến độ. Nếu được hỏi, hãy nói thẳng đây là độ trễ cố ý cho demo.
- Ghi lại IP ở dòng `Connect from another machine using one of: ...`. Dưới đây gọi là `<IP_A>`.

### Máy B: file mẫu và 2 client

```bash
rm -rf ~/netprog-demo && mkdir -p ~/netprog-demo/files ~/netprog-demo/downloads
printf 'hello from Machine B\n' > ~/netprog-demo/files/hello.txt
printf 'bob was here\n'         > ~/netprog-demo/files/bob-note.txt
head -c 209715200 /dev/urandom  > ~/netprog-demo/files/big.bin    # 200 MiB
nc -vz <IP_A> 9090                 # phải báo succeeded/open

./demo/run-split.sh client <IP_A> alice left     # cửa sổ Terminal 1
./demo/run-split.sh client <IP_A> bob right      # cửa sổ Terminal 2
```

Log của alice ở nửa dưới bên trái, của bob ở nửa dưới bên phải, luôn thấy cả hai. Hai GUI chồng nhau ở nửa trên: chuyển bằng **Cmd+Tab**, tiêu đề cửa sổ ghi `ALICE` hoặc `BOB`.

### Kiểm tra lần cuối

- [ ] Hai máy cùng mạng. Wi-Fi trường có thể chặn máy này gọi máy kia, nên **chuẩn bị sẵn hotspot điện thoại**.
- [ ] Tường lửa máy A cho phép Java nhận kết nối.
- [ ] macOS: **tắt Stage Manager** (Control Center → Stage Manager), nếu không GUI và log sẽ không hiện cùng lúc.
- [ ] Đã tập đủ một lượt trên đúng 2 máy và đúng mạng đó, có bấm giờ.
- [ ] Sau khi tập: tắt server, chạy lại các lệnh chuẩn bị ở cả hai máy.

---

## 2. Kịch bản

### Phần 0. Giới thiệu (1 phút)

**Nói:** "Hệ thống chia sẻ file theo nhóm, viết bằng Java, dùng TCP socket. Server chạy trên máy này, hai client alice và bob chạy trên máy kia."

Chỉ vào IP của máy A trên cửa sổ server để chứng minh là hai máy khác nhau.

### Phần 1. Socket, tài khoản, đăng nhập (3,5 phút, 6 điểm)

| # | Ai | Thao tác | Kết quả cần chỉ |
|---|---|---|---|
| 1 | alice, bob | Kiểm tra Host = `<IP_A>`, bấm **Connect** | Server, tab **Sessions**: 2 kết nối từ IP máy B |
| 2 | Server | Chỉ vào log ở nửa dưới | Gói `HELLO` nhận (`RX`) và gửi (`TX`) của từng kết nối. **→ Socket I/O (2đ)** |
| 3 | alice | User `alice`, Password `alicepass`, Full name `Alice Nguyen`, bấm **Register** | `AUTH_REGISTER OK`, `userId=1` |
| 4 | bob | Điền `alice` / `123456` / `Bob Tran`, bấm **Register** | Lỗi `USERNAME_TAKEN` |
| 5 | bob | Sửa thành `bob` / `bobpass`, bấm **Register** | OK, `userId=2` |
| 6 | alice | Sửa password thành `sai123`, bấm **Login** | Lỗi `INVALID_CREDENTIALS` |
| 7 | alice, bob | Nhập đúng password, bấm **Login** | Thanh trạng thái hiện `user=alice (id=1)`; tab **Sessions** hiện tên 2 người |
| 8 | bob | **Change Password**: `bobpass` → `bobpass2` | `AUTH_CHANGE_PASSWORD OK`. **→ Quản lý tài khoản (2đ)** |
| 9 | bob | **Logout**, sửa ô Password thành `bobpass2`, **Login** | Phiên bị hủy rồi tạo lại. **→ Đăng nhập và phiên (2đ)** |

### Phần 2. Nhóm và thành viên (5 phút, 7 điểm)

Tab **Groups**. Chọn dòng của nhóm trước khi bấm nút.

| # | Ai | Thao tác | Kết quả cần chỉ |
|---|---|---|---|
| 1 | alice | **Create…** nhóm `project`, rồi nhóm `lab` | 2 nhóm, role `ADMIN`. **→ Tạo nhóm (1đ)** |
| 2 | bob | **Refresh List** | Thấy cả 2 nhóm, role `NONE`. **→ Liệt kê nhóm (1đ)** |
| 3 | bob | Chọn `project`, bấm **Use Group** | Lỗi `FORBIDDEN_NOT_MEMBER`: người ngoài không xem được file |
| 4 | bob | Chọn `project`, **Join Request…**, nhập `Cho em vào nhóm` | alice nhận thông báo ngay, không cần tải lại |
| 5 | alice | Chọn `project`, **Pending Requests…**, OK | Yêu cầu số 1 của bob, `PENDING` |
| 6 | alice | **Review Request…**, nhập ID `1`, chọn ACCEPT | bob nhận thông báo `ACCEPTED`. **→ Xin vào và duyệt (2đ)** |
| 7 | alice | Chọn `project`, **Members** | alice `ADMIN`, bob `MEMBER`. **→ Liệt kê thành viên (1đ)** |
| 8 | alice | Chọn `lab`, **Invite User…**, nhập `bob` | bob nhận thông báo lời mời |
| 9 | bob | **My Invites**, rồi **Respond Invite…**, ID `1`, ACCEPT | alice nhận thông báo bob đã đồng ý. **→ Mời và chấp nhận (2đ)** |

### Phần 3. Thư mục, upload, download, phân quyền (4 phút, 6 điểm)

alice và bob cùng chọn `project`, bấm **Use Group**, rồi sang tab **Files**.

| # | Ai | Thao tác | Kết quả cần chỉ |
|---|---|---|---|
| 1 | alice | **Mkdir…** `docs` | Thư mục hiện ra (phần "create" của thao tác thư mục) |
| 2 | alice | **Mkdir…** `archive/2026`, tích **Create missing parents** | Tạo cả thư mục cha |
| 3 | alice | Nhấp đúp `docs`, **Upload…** `hello.txt`, bấm OK các hộp thoại | `UPLOAD OK` kèm mã SHA-256 |
| 4 | bob | Nhấp đúp `docs`, **Upload…** `bob-note.txt` | Thành viên thường cũng upload được |
| 5 | alice | **Refresh (ls)** | 2 file kèm kích thước, tác giả, thời gian. **→ Liệt kê thư mục (2đ)** |
| 6 | bob | **Refresh (ls)**, chọn `hello.txt`, **Download…**, lưu vào `~/netprog-demo/downloads` | `DOWNLOAD VERIFIED OK`. **→ Upload/Download (2đ)** |
| 7 | bob | Chọn `hello.txt`, **Delete…**, OK | Lỗi `FORBIDDEN_NOT_ADMIN`, file vẫn còn. **→ Phân quyền (2đ)** |

**Nói ở bước 7:** "Có ba mức quyền: người ngoài không vào được, thành viên được xem, upload và download, chỉ trưởng nhóm được đổi tên, di chuyển, sao chép và xóa. Server là nơi kiểm tra quyền."

### Phần 4. File lớn và streaming (3,5 phút, 3 điểm)

| # | Ai | Thao tác | Kết quả cần chỉ |
|---|---|---|---|
| 1 | alice | **Parent (..)** về `/`, **Upload…** `big.bin` (200 MiB) | Thanh tiến độ chạy; server, tab **Transfers** hiện số byte đã nhận |
| 2 | alice | Đọc kết quả ở **Notifications** | `chunks=6400`. **→ Streaming (1đ)** |
| 3 | bob | **Parent (..)**, **Refresh (ls)** | Thấy `big.bin` |
| 4 | alice, bob | Cùng **Download…** `big.bin`, lưu thành `a.bin` và `b.bin` | Hai thanh tiến độ chạy đồng thời |
| 5 | alice, bob | Đọc kết quả | Cả hai `VERIFIED OK`, SHA-256 giống nhau. **→ File lớn (2đ)** |

**Nói trong lúc chờ:** "File được chia thành các chunk 32 KiB nên không phải nạp cả file vào RAM. 200 MiB là 6400 chunk. Nhận xong, client tính lại SHA-256 và so với server."

**Nếu còn thời gian (1 phút):** bob tải lại `big.bin` thành `r.bin`, bấm **Abort Download…** rồi OK giữa chừng. Sau đó tải lại với **đúng tên `r.bin`**. Kết quả có `resumedFrom` lớn hơn 0, tức là tải tiếp chứ không tải lại từ đầu.

### Phần 5. Thao tác file và thư mục (3 phút, 5 điểm)

alice thao tác ở tab **Files**, bob mở tab **Notifications** để thấy thông báo liên tục. Nhập đường dẫn đầy đủ, bắt đầu bằng `/`.

**File**, bắt đầu trong `docs`:

| # | Nút | Chọn | Nhập | Kết quả |
|---|---|---|---|---|
| 1 | **Rename…** | `hello.txt` | `hello-v1.txt` | Đổi tên |
| 2 | **Copy…** | `hello-v1.txt` | `/docs/hello-copy.txt` | Có 2 bản |
| 3 | **Move…** | `hello-v1.txt` | `/archive/hello-v1.txt` | Biến mất khỏi `docs` |
| 4 | **Delete…** | `hello-copy.txt` | (không) | Đã xóa. **→ Thao tác file (2đ)** |

**Thư mục**, bấm **Parent (..)** về `/`:

| # | Nút | Chọn | Nhập | Kết quả |
|---|---|---|---|---|
| 5 | **Rename…** | `docs` | `reports` | Đổi tên |
| 6 | **Copy…** | `reports` | `/reports-copy` | Sao chép cả nội dung bên trong |
| 7 | **Move…** | `reports` | `/archive/reports` | Nhấp đúp `archive` để cho thấy, rồi **Parent (..)** |
| 8 | **Delete…** | `reports-copy` | Không tích Recursive | Lỗi `DIR_NOT_EMPTY`: chống xóa nhầm |
| 9 | **Delete…** | `reports-copy` | Tích **Recursive** | Đã xóa. **→ Thao tác thư mục (3đ)** |

### Phần 6. Xóa thành viên, rời nhóm, nhật ký (2 phút, 3 điểm)

| # | Ai | Thao tác | Kết quả cần chỉ |
|---|---|---|---|
| 1 | alice | Tab **Groups**, chọn `lab`, **Kick Member…**, User ID `2` | bob nhận thông báo; **Members** chỉ còn alice. **→ Xóa thành viên (1đ)** |
| 2 | bob | Chọn `project`, **Leave**, OK | alice nhận thông báo bob đã rời. **→ Rời nhóm (1đ)** |
| 3 | Server | Tab **Audit Log**, nhập `200`, **Apply** | Ai làm gì, lúc nào, kết quả ra sao; có cả dòng `DENIED` của bob. **→ Ghi nhật ký (1đ)** |

**Kết:** "Nhóm em đã trình bày đủ 18 chức năng. Mời thầy/cô đặt câu hỏi."

**Tổng: khoảng 22 phút nếu không làm phần tải tiếp.** Nếu đã qua phút 15 mà chưa xong Phần 4, hãy bỏ phần tải tiếp và các bước cố tình gây lỗi (Phần 1 bước 4 và 6, Phần 5 bước 8).

---

## 3. Bảng đối chiếu điểm

| Yêu cầu | Điểm | Phần |
|---|---|---|
| Xử lý luồng dữ liệu (streaming) | 1 | 4 |
| Socket I/O trên server | 2 | 1 |
| Đăng ký và quản lý tài khoản | 2 | 1 |
| Đăng nhập và quản lý phiên | 2 | 1 |
| Phân quyền | 2 | 2 (bước 3), 3 (bước 7) |
| Tạo nhóm | 1 | 2 |
| Liệt kê nhóm | 1 | 2 |
| Liệt kê thành viên | 1 | 2 |
| Xin vào nhóm và duyệt | 2 | 2 |
| Mời vào nhóm và chấp nhận | 2 | 2 |
| Rời nhóm | 1 | 6 |
| Xóa thành viên | 1 | 6 |
| Liệt kê nội dung thư mục | 2 | 3 |
| Upload/Download | 2 | 3 |
| File lớn | 2 | 4 |
| Thao tác file | 2 | 5 |
| Thao tác thư mục | 3 | 3 (tạo), 5 (còn lại) |
| Ghi nhật ký | 1 | 6 |
| **Tổng** | **30** | |

## 4. Xử lý sự cố

| Hiện tượng | Cách xử lý |
|---|---|
| Client không kết nối được | Kiểm tra IP, tường lửa máy A; chuyển cả hai máy sang hotspot rồi khởi động lại server để lấy IP mới |
| Bấm nút không thấy gì | Xem đầu tab **Notifications**; kiểm tra đã chọn dòng trong bảng chưa |
| `Local destination file already exists` | Lưu với tên khác |
| `big.bin` bị từ chối | Server thiếu cờ `--max-upload-bytes` |
| Client mất kết nối hoặc nút Connect bị mờ | Đóng client, mở lại, đăng nhập lại; dữ liệu trên server vẫn còn |
| ID không phải `1`, `2` | Còn dữ liệu cũ: dùng ID trong bảng **Pending Requests…**, **My Invites**, **Members** |
| Truyền file lớn quá chậm | Sửa `--chunk-delay-ms 2` thành `0` trong `demo/run-split.sh`, khởi động lại server (dữ liệu vẫn còn), mở lại client |
