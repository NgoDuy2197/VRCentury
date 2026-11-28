# VR Century

Biến điện thoại Android thành kính VR: chia đôi màn hình cho hai mắt, bù méo thấu kính,
xoay 360° theo chuyển động đầu, con trỏ nhìn-lâu-để-bấm.

```
VRCentury/
├── build-apk.bat            <- chạy file này để tự cài công cụ + build ra APK
├── android-app/             <- app điện thoại (Java, không phụ thuộc thư viện ngoài)
├── pc-server/               <- server chạy trên PC: stream màn hình + tiếng + nhận điều khiển
│   ├── run-server.bat       <- chạy server từ source (tự cài ffmpeg + audio backend)
│   ├── build-exe.bat        <- đóng gói thành 1 file .exe duy nhất
│   ├── usb-cable-setup.bat  <- chạy 1 lần khi nối bằng cáp USB (metric + tường lửa)
│   ├── server.py
│   ├── gamepad_map.json
│   └── dist/                <- sau khi build: VRCenturyServer.exe + bin/ffmpeg.exe
├── tools/make-icons.py      <- vẽ icon cho cả APK lẫn EXE
└── output/VRCentury.apk     <- APK sau khi build
```

---

## 1. Build APK

Nhấp đúp `build-apk.bat`. Script sẽ:

1. Dùng JDK sẵn có (JAVA_HOME hoặc JDK của Android Studio), nếu không có thì tải JDK 17 về `tools\jdk`.
2. Dùng Android SDK sẵn có (`ANDROID_HOME` hoặc `%LOCALAPPDATA%\Android\Sdk`), nếu không có thì tải
   command-line tools + `platforms;android-34` + `build-tools;34.0.0` về `tools\android-sdk`.
3. Tải Gradle 8.7 về `tools\gradle`.
4. Build và chép APK ra `output\VRCentury.apk`, hỏi cài qua USB nếu có máy cắm sẵn.

Mọi thứ nằm gọn trong thư mục `tools\` — xoá thư mục đó là sạch, không đụng vào hệ thống.

Yêu cầu: Windows 10 1803+ (cần `curl.exe` và `tar.exe` có sẵn) và mạng Internet cho lần build đầu.

Cài thủ công trên điện thoại: bật **Cài đặt → Bảo mật → Nguồn không xác định**, chép
`output\VRCentury.apk` sang máy rồi mở.

---

## 2. Căn chỉnh góc nhìn — LÀM TRƯỚC TIÊN

Mở app → mục **1. Căn chỉnh góc nhìn** ở ngay đầu màn hình:

1. Cầm điện thoại **đúng tư thế sẽ đặt vào kính** — nằm ngang, màn hình hướng vào mặt.
2. Nhìn thẳng về phía trước.
3. Bấm **CĂN CHỈNH NGAY** rồi **giữ yên 3 giây** cho đến khi đếm xong.

Hướng lúc đó trở thành hướng nhìn thẳng, ngang bằng, không nghiêng trong VR. Căn chỉnh được
lưu lại nên vào VR lần sau không phải làm lại.

Khác với "recenter" thông thường chỉ chỉnh hướng ngang, ở đây app lưu **toàn bộ hướng xoay**
(ngang + ngẩng/cúi + nghiêng). Nhờ đó dù quy ước trục cảm biến của máy có lệch thế nào,
căn chỉnh xong là thế giới nằm ngay ngắn — vì phép căn chỉnh triệt tiêu mọi độ lệch cố định.

Dòng chữ dưới nút hiện hướng ngang/dọc theo thời gian thực, dùng để kiểm tra cảm biến còn sống.
Trạng thái căn chỉnh hiện màu cam khi chưa căn, màu xanh kèm thời điểm khi đã căn.

Đang ở trong kính mà thấy lệch: bấm **Volume +**, hoặc nút **Căn chỉnh** trên thanh điều khiển —
cả hai đều căn chỉnh toàn phần và lưu lại.

## 2b. Hình bị ngược? Bốn công tắc, mỗi cái chữa một triệu chứng

Không đoán nữa: mỗi kiểu "ngược" có một công tắc riêng, bật độc lập, **không cần căn chỉnh lại**.

| Triệu chứng | Bật |
|---|---|
| Chữ đọc ngược như soi gương ("Quay lai" thành "ial yauQ") | **Gương ngang** |
| Ảnh lật trên thành dưới | **Lật dọc** |
| Ngửa đầu mà cảnh đi xuống, quay phải mà cảnh chạy phải | **Đảo chuyển động đầu** |
| Hình đúng chiều nhưng chiều sâu lộn (thấy lõm thay vì lồi) | **Đổi mắt trái/phải** |

Gương ngang + Lật dọc bật cùng lúc = ảnh quay 180°.

Đổi được ở ba nơi: màn hình chính (mục **Chế độ nhìn**), tab **Hiển thị** trong kính, và
**bảng dưới chân**.

### Vì sao chuyển động từng bị ngược

`SensorManager` lưu ma trận xoay **theo hàng** — thấy rõ ở `getOrientation()`: nó đọc trục Y của
máy trong toạ độ thế giới là `R[1], R[4], R[7]`, tức là cột 1 của ma trận *device → world* lưu
theo hàng. Còn `android.opengl.Matrix` đọc mảng **theo cột**. Nghĩa là cùng 16 số đó, khi đưa cho
`Matrix`, đã mang nghĩa *world → device* — đúng bằng cái view matrix cần dùng.

`HeadTracker` cũ còn transpose nó một lần nữa, biến view matrix thành *device → world*, nên mọi
chuyển động đầu đẩy thế giới sai chiều trên **tất cả các trục**. Bỏ cái transpose đó là hết
(vẫn giữ công tắc *Đảo chuyển động đầu* cho máy nào có cảm biến lệch thật).

## 2c. Bảng dưới chân

Cúi đầu xuống chân là có một bảng nút luôn ở đó (bám theo đầu, không bao giờ mất):

- **CĂN CHỈNH LẠI (3s)** — bấm rồi *nhấc đầu lên nhìn thẳng*, đếm 3 giây mới căn. Bấm bằng
  mắt nghĩa là lúc bấm bạn đang nhìn xuống chân, nếu căn ngay thì "phía trước" sẽ thành dưới
  chân — nên phải có khoảng chờ.
- **Gương ngang / Lật dọc / Đổi mắt / Đảo chuyển động** — bốn công tắc ở mục 2b.
- **Chuột PC** — bật/tắt việc dùng mắt điều khiển chuột máy tính (xem mục 3).
- **Chậm hơn / Nhanh hơn** — đổi thời gian nhìn-để-bấm ngay tại chỗ.

## 3. Ba chế độ

Mở app → màn hình chọn chế độ (đây là màn hình 2D bình thường, chỉnh xong mới đút vào kính).
Chọn **Thư viện ảnh / video** là vào thẳng danh sách album, không phải qua tab Web.

### Chế độ 1 — Standalone (không cần máy tính)

Trình duyệt VR đầy đủ. Trang chủ trong kính có 4 tab:

| Tab | Nội dung |
|---|---|
| **Web** | Ô địa chỉ + bàn phím ảo, bookmark, quản lý cửa sổ |
| **Thư viện** | Ảnh/video trong máy, chọn kiểu chiếu, bật camera làm nền |
| **Máy tính** | Kết nối/dò tìm PC, bật "đầu làm chuột" |
| **Hiển thị** | Zoom, khoảng cách, độ cong, IPD, FOV, méo thấu kính |

### Chế độ 2 — Stream từ máy tính

Chạy `pc-server\run-server.bat` trên PC → nó in ra IP. Nhập IP đó vào app (màn hình đầu
hoặc tab "Máy tính" trong kính) → màn hình PC hiện lên thành màn hình cong khổng lồ,
**kèm âm thanh của máy tính**.

Điều khiển:
- **Nhìn để rê chuột** (mặc định **TẮT** — quay đầu không nên kéo chuột của máy đang đọc; bật ở
  tab Hiển thị hoặc nút "Chuột theo mắt" trên bảng sau vai): điểm nhìn trên panel = vị trí chuột
  tuyệt đối, nhìn lâu = click trái.
  Tắt được bằng nút **Chuột** trên thanh điều khiển (hoặc **Chuột PC** ở bảng dưới chân) — tắt
  thì điện thoại chỉ còn là cái màn hình, chuột trên máy tính bạn tự cầm.
- **Đầu làm chuột** (bật ở tab "Máy tính"): xoay đầu → chuột chuyển động tương đối. Đây là
  chế độ dùng cho game FPS.
- **Tay cầm Bluetooth**: kết nối tay cầm với điện thoại, app chuyển tiếp sang PC. Mapping mặc
  định: stick trái → WASD, stick phải → chuột, cò → chuột trái/phải, A → Space. Sửa trong
  `pc-server\gamepad_map.json` (giá trị là mã Windows virtual-key).

#### Độ trễ: hai đường nối máy tính ↔ điện thoại

Video giờ đi bằng **UDP** (tiếng và điều khiển vẫn trên TCP). Chọn một trong hai đường; app tự
nhận ra đang đi đường nào và ghi trên dòng trạng thái (`cap USB, UDP - mat 0 goi, ...`).

**Đường 1 — không dây**

1. Cách ngắn nhất: bật **Mobile Hotspot** trên chính máy tính (Settings → Network → Mobile
   hotspot, băng tần **5 GHz**), cho điện thoại bắt vào đó. Hình đi thẳng PC → điện thoại, không
   vòng qua router. Hoặc dùng router sẵn có, miễn là 5 GHz.
2. Chạy server, trong app bấm **Dò tìm máy tính** → chọn IP.

**Đường 2 — cáp USB (USB tethering), không cần ADB**

1. Cắm cáp **dữ liệu** USB → Type-C, trên điện thoại bật **Chia sẻ kết nối qua USB / USB
   tethering**. Windows hiện thêm một card mạng (Remote NDIS / UsbNcm).
2. Chạy `pc-server\usb-cable-setup.bat` **một lần** (tự xin quyền admin). Nó:
   - đặt **Interface metric = 100** cho card USB. Không làm bước này thì Windows tưởng điện
     thoại là đường ra Internet và đẩy lưu lượng của máy tính sang đó (tốn data, rớt Wi-Fi).
     Metric cao → máy tính vẫn ra mạng bằng Wi-Fi; riêng điện thoại thì vẫn đi cáp vì nó nằm
     ngay trên dải mạng của cáp.
   - mở tường lửa 47810/TCP + 47811/UDP cho **mọi profile**: Windows xếp card tethering vào
     "Public", luật chỉ cho "Private" không có tác dụng ở đó.
   Làm tay cũng được: `ncpa.cpl` → chuột phải card USB → Properties → IPv4 → Advanced → bỏ
   *Automatic metric*, nhập 100.
3. Chạy server. Màn hình khởi động liệt kê từng IP kèm loại đường (`USB CABLE`, `Wi-Fi`,
   `Mobile Hotspot`) và cảnh báo nếu metric card USB chưa cao hơn Wi-Fi.
4. Trong app bấm **Dò tìm máy tính** → mục có chữ **cáp USB** đứng đầu.

Hai card chạy song song không giẫm nhau: server **bind socket UDP vào đúng địa chỉ mà điện
thoại đã kết nối tới**, nên hình luôn đi cùng đường với kết nối điều khiển, không phụ thuộc
default route.

#### Trễ nằm ở đâu — đo trên máy này (12 luồng CPU, 1920×1080 → 1600×900@60)

| Chỗ | Trước | Sau | Đo bằng |
|---|---|---|---|
| x264 `sliced-threads=0` → chuyển sang **frame threading**, giữ lại (số luồng − 1) khung | **+240 ms** | 0 | thời điểm gói ra khỏi encoder so với pts, cùng nguồn `-re` |
| `ddagrab` một luồng, `hwdownload` luồng khác → hàng đợi giữa hai luồng luôn đầy | **145 ms** (trung vị) | **13 ms** | (lúc tới − pts) so với khung tươi nhất |
| Luồng H.264 thô không có dấu hết-khung → khung N chỉ được giải mã khi khung N+1 bắt đầu tới | 1 khung (16,7 ms @60) | 0 | theo cấu trúc: server giờ gửi từng access unit trọn vẹn |
| TCP: mất 1 gói là mọi khung phía sau đứng chờ | không giới hạn | chờ gói gửi lại tối đa 0,25–0,6 s rồi bỏ khung đó | giả lập mất 3% / 15% gói: lấy lại 652/652 và 2980/2980, bỏ 0 khung |

Ba dòng đầu là **ở máy tính**, nên đổi mạng không chữa được — đó là lý do stream chậm cả khi
Wi-Fi tốt.

Cách làm, theo từng dòng:

- **Encoder**: bỏ `sliced-threads=0`. `-tune zerolatency` vốn đã là sliced threads (0 khung trễ).
  Nhiều slice mỗi khung không còn là vấn đề vì điện thoại nhận **cả access unit trong một input
  buffer**. Encoder phần cứng cũng được đặt tương ứng (`h264_qsv -async_depth 1`, mặc định là 4
  khung xếp hàng; `h264_amf -async_depth 1`, mặc định 16; `h264_nvenc -zerolatency 1 -delay 0`).
- **Chụp màn hình**: cả chuỗi `ddagrab,hwdownload,format,scale` nằm **trong cùng một graph
  chụp** + `-thread_queue_size 1`. Máy không kịp 60 fps thì bỏ khung ở nguồn (lần chụp kế lấy
  hình *lúc đó*), không xếp hàng khung cũ.
- **Ranh giới khung**: ffmpeg xuất **FLV** ra pipe (tag có độ dài) thay cho H.264 thô, server
  tách ra từng khung và đổi lại Annex-B, chèn SPS/PPS trước mỗi keyframe.
- **Truyền**: mỗi khung cắt thành datagram ≤ 1200 byte, có số thứ tự. Điện thoại thấy thiếu số
  nào thì xin lại đúng số đó qua kênh điều khiển (`{"t":"nack","s":[...]}`), server giữ ~1,5 s
  datagram gần nhất để gửi lại. Khung có lỗ được chờ 0,25–0,6 s (tuỳ độ trễ khứ hồi đo được);
  quá thì bỏ và chạy tiếp từ keyframe kế (1 giây một cái). Chi tiết ở mục "Giật / treo hình"
  ngay dưới.
- **Điện thoại**: giữ `WifiLock` chế độ `FULL_LOW_LATENCY` (Android 10+) trong lúc stream để
  radio Wi-Fi không ngủ giữa các beacon; decoder bật `KEY_LOW_LATENCY` + các khoá vendor tương
  đương.

Không cần cấu hình gì: app tự xin UDP trong handshake. Nếu **4 giây sau khi kết nối mà không
có datagram nào tới** (có thứ gì giữa hai máy chặn UDP), app báo
`UDP khong toi duoc dien thoai - chuyen sang TCP` và kết nối lại bằng TCP. Ép TCP từ phía
server:

```bash
VRCenturyServer.exe --no-udp
```

Bảng trên đo ở **phía máy tính**. Phần trên điện thoại (giải mã `MediaCodec`, Wi-Fi thật) đo ở
mục kế. [Unverified] Đường **USB tethering** chưa được thử với cáp thật.

**Giới hạn còn lại**: ffmpeg dạng dòng lệnh không ép được keyframe theo yêu cầu, nên khi một
khung mất hẳn thì hình đứng tới keyframe kế (tối đa 1 giây). Trên máy đo, đường chụp
`ddagrab` + x264 giữ được khoảng 55–59 fps chứ không tròn 60 (chụp lỡ nhịp ~3–8% số khung);
thử mã hoá thẳng trên GPU Intel (`h264_qsv` zero-copy) thì fps không hơn mà trễ lại tệ hơn
(trung vị 27 ms, p95 87 ms so với 14 / 29 ms của x264), nên mặc định vẫn là x264.

#### Giật / treo hình trên Wi-Fi — đo trên điện thoại thật

Đo trên Redmi Note 8 (Snapdragon 665, decoder `c2.qti.avc.decoder`), Wi-Fi **2,4 GHz** 802.11n
link 65 Mbps, máy tính ở 5 GHz cùng router. Nguồn hình là `--capture pattern`: hình thử toàn
chuyển động, khung nào cũng to hết mức bitrate cho phép — đúng cái mà mở video toàn màn hình
gây ra cho luồng stream.

| | Bản UDP đầu tiên | Bây giờ |
|---|---|---|
| Datagram server phải gửi lại | **4.400/giây**, nhiều hơn cả 2.640/giây gửi mới | 0,1–1,6% |
| Khung hiện ra | giật, treo | **60,2 khung/giây** suốt 74 giây |
| Khung bị bỏ | liên tục | 0 |
| Mất thật / lấy lại được | — | 0,59% / 100% |
| Khung chờ lâu nhất | — | 68 ms |
| Lúc mới kết nối | đứng hình ~1,5 giây | có hình sau 0,1–0,3 giây |

Bốn lỗi, cái nào cũng tìm ra nhờ dòng log 2 giây một lần trên điện thoại:

1. **Xin gửi lại tự gây nghẽn.** App xin lại mỗi gói thiếu **mỗi 8 ms**, server cứ xin là gửi.
   Trên Wi-Fi có tải, câu trả lời mất lâu hơn thế, nên mỗi gói mất được xin — và được gửi —
   nhiều lần; bản sao chiếm chỗ của luồng thật, mất thêm, xin thêm. Đường truyền tải được
   ~39 Mbps, luồng 25 Mbps, vậy mà server đẩy tổng cộng ~68 Mbps. Chỉ lộ ra khi khung to (video);
   màn hình tĩnh mỗi khung vài gói nên êm. Giờ: app đo thời gian khứ hồi và chỉ xin lại sau khi
   câu trả lời rõ ràng đã phải tới (tối thiểu 30 ms); server không gửi một gói hai lần trong
   15 ms và tổng số gửi lại không quá 25% luồng.
2. **Gói đến trễ bị coi là gói mất.** Trên Wi-Fi khoảng **15% số gói** phát hỏng lần đầu, sóng
   tự phát lại, gói tới trễ vài ms và sai thứ tự — không mất gì cả. App xin lại ngay nên server
   gửi thừa ~10% luồng, và tỉ lệ "mất" trông như 8–12% ở **mọi** bitrate. Giờ một khoảng trống
   chỉ thành "mất" khi nó thiếu lâu hơn mức trễ bình thường (tự đo, 4–25 ms).
3. **Bỏ khung quá sớm.** Sóng khựng 50–100 ms (đo được: khứ hồi nhảy từ 3 lên 54 ms) là đủ vượt
   hạn chờ 90 ms cũ; bỏ một khung thì mọi khung sau đó vô dụng tới keyframe kế, tức đổi một cú
   khựng không ai để ý lấy 1,5 giây đứng hình. Giờ chờ 0,25–0,6 s rồi phát dồn phần tồn; keyframe
   1 giây một cái thay vì 2; và khi hàng đợi giải mã đang tồn ≥ 12 khung mà keyframe tới thì
   **nhảy thẳng tới keyframe đó** (về lại "hiện tại" thay vì chạy trễ).
4. **Keyframe quá to.** Bộ đệm rate-control 1/8 giây cho phép keyframe 390 KB = 325 datagram;
   đường 39 Mbps cần 80 ms mới chuyển xong, các khung sau xếp hàng phía sau. Giờ bộ đệm là 3
   khung (156 KB ở 25 Mbps).

Kèm theo:

- **Giải mã tách khỏi luồng nhận.** Trước đây luồng nhận gói vừa nhận vừa đẩy khung vào decoder,
  decoder bận là việc xin lại gói cũng trễ theo. Decoder còn được **tạo sẵn** ngay lúc kết nối
  (phần tạo mất ~270 ms trong ~420 ms khởi động trên máy đo).
- **Bitrate theo tốc độ link.** Trên Wi-Fi, app không xin quá **1/3 tốc độ link** đang có
  (link 65 Mbps → xin 21 thay vì 25). Trên cáp USB thì không giới hạn. Nếu mất thật ≥ 8% (hoặc
  bỏ ≥ 3 khung) trong 3 cửa sổ 2 giây liên tiếp, app tự kết nối lại ở 2/3 bitrate và báo
  `duong truyen khong tai noi X Mbps - giam con Y Mbps`. Bấm **Thử lại ngay** để về bitrate gốc.

Tự xem đường truyền của mình (điện thoại cắm cáp, bật USB debugging):

```bash
adb logcat -s StreamSource
```

```
stat 2s: 4362 goi, den tre 657, mat 0 (0%), lay lai 0 | khung nhan 120, cham>30ms 0, bo 0,
cho lau nhat 18 ms | khu hoi 2 ms | hang doi giai ma 0, hien 120 khung, decoder bo 0 | 21 Mbps
```

`den tre` = gói tới sai thứ tự (bình thường trên Wi-Fi), `mat` = gói phải xin lại, `bo` = khung
bỏ hẳn (mỗi lần là một lần đứng hình), `hien` = khung thật sự ra màn hình trong 2 giây.
Thử sức tải của đường truyền mà không cần mở video:

```bash
VRCenturyServer.exe --capture pattern
```

**Vẫn nên đổi mạng**: điện thoại ở 2,4 GHz thì mỗi khung 21 Mbps mất 15–27 ms mới tới đủ (đo
được ở cột `cho lau nhat`), chưa kể nhiễu. Cho điện thoại bắt SSID 5 GHz của cùng router, hoặc
đi cáp USB.

[Unverified] Chưa thử với đúng MPC-HC đang phát video; hình thử `pattern` thay cho nó. Chưa thử
trên máy khác ngoài Redmi Note 8.

#### Không nghe thấy tiếng?

**Lỗi thật đã sửa trong lần này:** server viết JSON handshake dạng `"audio_on": true` (có dấu
cách), còn app tìm đúng chuỗi `"audio_on":true` — không bao giờ khớp, nên app **luôn tắt
tiếng** khi nối tới máy tính (nối tới điện thoại-làm-server thì không bị). Cùng lý do, mọi số
trong handshake (`audio_rate`, `w`, `h`...) đều rơi về giá trị mặc định. Giờ app đọc được cả
hai dạng và server viết dạng không dấu cách.

Đo trên máy thật thì đường tiếng chạy đủ 192 KB/s PCM, nhưng có hai điều phải biết:

1. **WASAPI loopback không sinh ra dữ liệu khi loa đang im.** Không phát gì thì không có gói
   tiếng nào cả — đó là cách driver hoạt động, không phải lỗi. Mở một bản nhạc rồi xem dòng
   `tieng:` trên thẻ trạng thái (và trên thanh điều khiển) có chạy số KB/s hay không.
2. Hai lỗi thật đã sửa trong `server.py`:
   - Nối máy lúc PC đang im lặng thì luồng tiếng **chết vĩnh viễn** (`pump_audio` coi lần đọc
     rỗng là hết nguồn). Giờ nó chờ bằng `get_read_available()` và sống qua mọi quãng im.
   - Đóng stream WASAPI khi luồng đọc còn đang ở trong `read()` làm **cả server segfault**
     (exit 139) — client ngắt một lần là server chết, lần sau kết nối không ra gì. Giờ có
     lock quanh mọi lệnh PortAudio.

Sửa xong phải **chạy lại server** (hoặc build lại EXE) mới có hiệu lực.

#### Tốc độ: đổi cách chụp màn hình, không phải đổi con số FPS

Server yêu cầu 60 fps từ trước rồi; cái không cho nó đạt 60 là **cách chụp**. `gdigrab` là GDI
BitBlt: copy cả desktop qua CPU. Đo trên máy này, 1600×900:

| Đường chụp + mã hoá | Kết quả |
|---|---|
| `gdigrab` + libx264 (cũ) | **51 fps, speed 0,99×** — đã sát trần, hụt một nhịp là rơi khung |
| `ddagrab` + libx264 (mới) | **60 fps, speed 1,00×, drop=0** |
| `ddagrab` + `h264_qsv` | 54 fps (chạy được trên máy này) |
| `h264_nvenc` / `h264_amf` | 0 khung — máy này không có |

`ddagrab` là **Desktop Duplication API**: bản copy nằm trên GPU. Server giờ **tự dò**: kiểm tra
ffmpeg có filter đó không, rồi **chạy thử 4 khung** để chắc chắn máy thật sự dùng được (một build
có filter vẫn có thể chết trên máy không có thiết bị D3D11), thấy được thì dùng, không thì lùi về
`gdigrab`. Dòng khởi động in ra `capture : ddagrab` hoặc `gdigrab` nên nhìn là biết đang chạy
đường nào.

Kèm theo:

- **Bitrate mặc định 12 → 25 Mbps** (cả server lẫn app). 1600×900@60 qua encoder ultrafast baseline
  cần chỗ đó, không thì nhoè và vỡ khi có chuyển động — "chậm" nhiều khi là "nhoè".
- `-probesize` 32M → 2M: bớt gần một giây chờ lúc bắt đầu, format của ảnh desktop thì không có gì
  phải dò.
- Bỏ luôn bộ `scale` khi kích thước yêu cầu **đúng bằng** kích thước chụp — không đổi kích thước
  thì không cần khâu đổi kích thước.
- SPS/PPS luôn đi trước mỗi keyframe, để MediaCodec trên điện thoại bắt được hình ngay và lấy
  lại được nếu mất đồng bộ. (Trước đây nhờ `-bsf:v dump_extra`; giờ server tự chèn khi tách
  khung từ FLV.)
- Encoder phần cứng có sẵn sau cờ `--encoder auto|nvenc|qsv|amf` (mặc định vẫn `x264` — dòng
  bitstream mà điện thoại đang giải mã tốt). Server cũng **chạy thử** encoder trước khi tin.

```bash
VRCenturyServer.exe --encoder auto
```

#### Thẻ trạng thái không còn dính theo đầu

Thẻ này từng `headLocked = true` để không thể bỏ sót. Nhưng khi chưa kết nối được thì nó là **thứ
duy nhất trên màn hình**, và một tấm thẻ bám theo đầu thì quay đầu kiểu gì cũng thấy nó ở chính
giữa — cả thế giới trông như dính vào mặt. Giờ nó **đứng một chỗ**, ngay hướng thẳng trước mặt,
đúng chỗ màn hình PC sẽ hiện ra.

Thẻ cũng có thêm **nút "Dò tìm máy tính"**: bấm là quảng bá UDP, thấy server nào thì hiện thành
nút IP, bấm một cái là kết nối — không phải gõ IP bằng mắt. Dưới cùng in **địa chỉ của chính điện
thoại** ("Điện thoại này: 192.168.1.55 - máy tính phải cùng dải 192.168.1.x"), vì nguyên nhân
không kết nối được hay gặp nhất là hai máy khác dải mạng, và nhìn hai con số cạnh nhau là biết.

#### Khi chưa có hình

Trong kính luôn có một **thẻ trạng thái** trôi trước mặt cho tới lúc khung hình đầu tiên
được giải mã: nó hiện IP đang gọi, lý do lỗi (ví dụ `Connection refused` = server chưa chạy
hoặc tường lửa chặn), kèm nút **Thử lại ngay**. App cũng **tự kết nối lại mỗi 2,5 giây**, nên
bật server sau khi đã đeo kính vẫn chạy được — không phải tháo kính ra làm lại.

#### Âm thanh PC

Server bắt tiếng bằng **WASAPI loopback** (`pyaudiowpatch`) — thu thẳng cái mà loa đang phát.
**Không cần driver, không cần bật Stereo Mix, không cần chỉnh gì cả.** `run-server.bat` tự cài
gói này vào môi trường riêng `.venv` ở lần chạy đầu; `build-exe.bat` đóng gói sẵn vào exe.

Thứ tự ưu tiên server tự chọn:

1. **WASAPI loopback** — mặc định, chạy trên mọi máy Windows.
2. **DirectShow loopback** — tự dò Stereo Mix / VB-Cable / virtual-audio-capturer nếu có.
3. **Không có** — server in cảnh báo to ở màn hình khởi động và chỉ stream hình; app trên
   điện thoại cũng hiện `video only` kèm lý do.

Kiểm tra trước khi chạy:

```bash
VRCenturyServer.exe --list-audio
```

Tắt tiếng, hoặc ép dùng một thiết bị DirectShow cụ thể:

```bash
VRCenturyServer.exe --audio off
```

```bash
VRCenturyServer.exe --audio "Stereo Mix (Realtek(R) Audio)"
```

Âm thanh truyền dạng PCM 16-bit thô (48 kHz stereo ≈ 1,5 Mbps) nên không cần giải mã trên
điện thoại — độ trễ thấp nhất có thể. Nếu mạng nghẽn, app bỏ gói cũ thay vì phát trễ để
tiếng bám theo hình.

### Chế độ 2b — Điện thoại làm server (không cần máy tính)

Máy A phát màn hình của chính nó, máy B đeo kính và xem. Dùng đúng giao thức của
`pc-server`, nên máy B không cần biết bên kia là điện thoại hay PC.

**Trên máy phát (A):** mở app → **Điện thoại này làm server (phát màn hình)** →
chọn độ phân giải tối đa / FPS / bitrate / âm thanh → **BẮT ĐẦU PHÁT** → Android hỏi
quyền quay màn hình, bấm đồng ý. Màn hình hiện danh sách `IP:cổng` của máy A.

**Trên máy xem (B):** nhập IP đó vào ô "IP máy tính" rồi vào **Kết nối máy tính (stream)**,
hoặc bấm **Tìm máy tính trong mạng** — máy A trả lời quảng bá UDP nên hiện ra kèm tên máy.

| Mục | Chi tiết |
|---|---|
| Hình | MediaProjection → MediaCodec H.264 phần cứng, một bộ mã hoá phục vụ **nhiều máy xem** cùng lúc |
| Tiếng | **Trong máy** = `AudioPlaybackCapture` (cần Android 10+, chỉ bắt được app cho phép ghi lại tiếng của chúng); **Micro**; hoặc **Tắt** |
| Kích thước | Máy xem xin kích thước của nó, server cắt xuống cho vừa mức tối đa đã đặt trên máy phát |
| Chạy nền | Foreground service + thông báo có nút "Dừng"; giữ WifiLock/WakeLock để mạng không ngủ |
| Điều khiển | **Không có.** Android không cho một app điều khiển chuột/phím của app khác, nên handshake trả `"input":false` và máy xem chỉ nhìn |

Màn hình máy phát phải đang bật thì mới có hình để quay — tắt màn hình là luồng đứng lại.

### Chế độ 3 — Thư viện ảnh/video

Duyệt theo **album** đúng như ứng dụng ảnh: tab Thư viện mở ra danh sách album (Camera,
Screenshots, Download...) kèm ảnh đại diện và số lượng. Nhìn vào một album để mở, rồi:

- Nhìn vào **một mục bất kỳ** → bắt đầu xem từ mục đó và chạy tiếp hết album. Lúc này các cửa
  sổ web **tự ẩn đi**, chỉ còn ảnh trước mặt — mở lại bằng nút "Trang chủ" trên thanh điều khiển.
- Nút **Xem tất cả album này** → chạy từ đầu.
- Nút **< Tất cả album** để quay lại danh sách.

**Trình chiếu tự động**:

| Loại | Cách chuyển |
|---|---|
| Ảnh | Chuyển sau số giây bạn đặt (mặc định 6, chỉnh 1–120 bằng nút −/+) |
| Video | **Tự phát ngay**, chạy hết clip rồi mới chuyển sang mục kế |

Bật/tắt **Tự động chuyển** và **Lặp lại album** ngay trên thẻ Trình chiếu. Nút **< Ảnh** /
**Ảnh >** có sẵn trên thanh điều khiển trong kính để nhảy tay lúc nào cũng được; thanh này
cũng hiện vị trí đang xem (`album 3/42`).

Ba kiểu chiếu — chọn trước khi mở album:
- **Màn hình phẳng** — ảnh/video nổi trên một panel cong trước mặt.
- **180 vòm** — ảnh/video fisheye/VR180 phủ nửa cầu.
- **360 bao quanh** — ảnh/video equirectangular phủ toàn bộ không gian.

**Camera làm nền**: bấm "Bật camera làm nền" → camera sau trở thành khung cảnh phía sau, ảnh và
video nổi đè lên (kiểu AR). Nếu ảnh camera bị nghiêng, bấm "Xoay camera 90" vài lần.

---

## 4. Nhiều cửa sổ

- **Cửa sổ mới** ở tab Web, hoặc `target=_blank` trên trang web → tự mở panel mới.
- **Tách tab sang cửa sổ mới** — ném trang đang xem sang một panel riêng.
- **Ném sang trái / phải / lên trên** — đặt cửa sổ đang chọn ra vị trí đó quanh người.
- Các cửa sổ tự xếp thành vòng cung; nhìn sang trái/phải là thấy.

Bảng điều khiển nằm chếch bên phải (xem mục 2c), chia **4 tab**: **Cửa sổ** (Trang chủ, Tab mới,
**Quay lại** = về trang chủ, **↩ Trang trước** = lịch sử của chính trang, Tải lại, Thu nhỏ/Phóng
to, Ném trái/giữa/phải/lên, Đóng tab, Thoát VR), **Hướng nhìn** (căn chỉnh, cách bấm, bốn công tắc
chiều hình ảnh, **xoay/lật bàn tay**), **Ảnh, camera** (camera thật, đổi lens, xoay camera,
**zoom camera ±**, ảnh trước/sau, **tự chuyển ảnh-video BẬT/TẮT**, tốc độ bấm), và **Màu sắc**.

---

## 5. Điều khiển & phím tắt

| Thao tác | Kết quả |
|---|---|
| Nhìn vào nút ~3 giây | Bấm (vòng tròn tiến trình quanh con trỏ) |
| **Giữ + vuốt trên mặt kính** | Cuộn trang y như vuốt điện thoại (có cả đà) |
| **Nhìn vùng sáng ở mép trên/dưới trang web** | Cuộn trang, ở chế độ nhìn-giữ |
| Volume + | Căn chỉnh toàn phần hướng nhìn (lưu lại luôn) |
| Volume − | Play/Pause video, hoặc căn chỉnh nếu không có video |
| Back (phím máy) | Lùi một bước, và **luôn kết thúc ở Trang chủ**: hiện lại nút đã ẩn → thoát trò chơi → dừng chiếu ảnh → tắt camera → tắt ảnh 360 → đóng ảnh/video đang xem → lùi trong trang → hết thì thoát VR |
| Nút **Quay lại** trong kính | Đúng cùng một bước lùi đó |

Mỗi bước lùi ra khỏi một chế độ (trò chơi, chiếu ảnh, camera, ảnh 360) đều **mở lại Trang chủ**
ngay sau đó, nên không bao giờ lùi vào một thế giới trống. Lùi trong trang web mà hết lịch sử thì
cũng về Trang chủ.

### Nút "Quay lại" — hai lần sửa

Lần đầu: nó gọi `goBack()` trên **WebView chứa chính cái nút** — bảng điều khiển, mà bảng đó không
có lịch sử nào, nên bấm là im lặng.

Lần hai: sửa thành "lùi một bước trong lịch sử của cửa sổ trước mặt" — vẫn không về trang chủ, vì
**trang web hiện đại đẩy một mục lịch sử cho mỗi lần bấm** (YouTube làm đúng thế). Lùi từng mục là
đi ngang mãi trong chính trang đó, không bao giờ tới trang chủ.

Bây giờ dứt khoát: **Quay lại = về Trang chủ.** Nếu đang ở trong một chế độ (trò chơi, chiếu ảnh,
camera, ảnh 360, đang xem ảnh/video/stream) thì bước đó là *ra khỏi chế độ*, rồi mở Trang chủ ngay
sau. Lịch sử của chính trang web có nút riêng: **↩ Trang trước**.

Bàn phím ảo tự rút thời gian nhìn xuống 420 ms khi mở để gõ nhanh hơn, trả lại như cũ khi đóng.

**Chống bấm oan** — hai lớp: `dwell` (mặc định **3000 ms**, chỉnh ở màn hình chính, tab Hiển
thị, hoặc bảng dưới chân) và `dwellCool` (mặc định 900 ms nghỉ giữa hai lần bấm). Ngoài ra sau
mỗi lần bấm, **phải nhìn ra khỏi nút đó** rồi nhìn lại mới bấm được lần nữa — nhìn đứng một chỗ
không còn bấm liên tù tì.

### Nút luôn là lớp trên cùng

Panel được vẽ **hai lượt**: nội dung trước (có kiểm tra độ sâu với nhau), rồi các bảng nút với
**depth test tắt** — nên nút luôn nằm trên, bất kể màn hình đang ở khoảng cách nào. Trước đây kéo
cửa sổ vào gần hơn cái dock (thanh trượt khoảng cách cho tới 1,2 m) là màn hình che mất nút, và
còn tệ hơn: **tia nhìn cũng đụng màn hình trước**, nên nút vừa bị che vừa không bấm được. Giờ thứ
tự kiểm tia nhìn cũng đảo theo — nút được hỏi trước.

### Con trỏ và nút "ẩn hết nút"

- Nút **Ẩn hết nút** và cái tab **▲ Hiện nút** đều mang `data-dwell="always"`: **nhìn giữ là bấm
  được, bất kể đang ở chế độ chạm hay chế độ nhìn**. Trang tự khai điều đó, vì trang là chỗ biết
  nút nào là nút không thể thiếu — cái trạng thái không còn gì trên màn hình đúng là cái trạng
  thái không được phép có một công tắc không dùng được.
- Khi đang **ẩn hết nút**, **tâm định hướng cũng ẩn** trong lúc mắt đang ở trên màn hình đang xem;
  chỉ khi nhìn ra ngoài màn hình (hoặc vào một bảng nút) nó mới hiện. Một cái chấm nằm giữa bộ
  phim là một cái chấm nằm giữa bộ phim.

### Hàng nút dưới chân — 9 nút

| Nút | Việc |
|---|---|
| VR Browser | Về trang chủ trong kính |
| Stream máy tính | Nối tới IP đã lưu, chưa có thì mở tab Máy tính |
| Thư viện ảnh | Mở danh sách album |
| Camera sau | Camera sau phủ cả màn hình + hình đè ở giữa (mục 5c) |
| Đổi hình đè | Sang ảnh / mô hình kế tiếp trong danh sách đã tích |
| Trò chơi quả bóng | Bật/tắt trò chơi (mục 5b) |
| **Cách bấm** | Đổi giữa *chạm màn hình* và *nhìn giữ* — trước đây phải quay sang bảng sau vai mới đổi được |
| **Cỡ màn hình** | Nhảy lần lượt 5 cỡ: Làm việc 70° → Lớn 90° → Rạp phim 120° → IMAX 160° → Bao quanh 220°, nhãn nút hiện cỡ đang dùng (xem mục dưới) |
| **Ẩn hết nút** | Ẩn toàn bộ nút, chỉ để lại thứ đang xem |

**Ẩn hết nút** không xoá sạch mọi thứ: bảng điều khiển và danh sách tab trên trần biến mất hẳn,
còn hàng nút dưới chân co lại thành **một cái tab nhỏ "▲ Hiện nút"** ở dưới tầm mắt. Trong kính
không có chuột, không có bàn phím — một công tắc mà không có đường bấm lại là một cái bẫy. Phím
**Back** của máy cũng hiện nút lại (đây là bước lùi đầu tiên của nó).

### Vì sao "Cỡ màn hình" từng bấm mà không thấy gì

Bốn lỗi cộng lại, đều đã sửa. **Cái thứ tư là cái thật sự làm nó chết:**

0. **Trò chơi quả bóng để lại bộ nhận dạng bàn tay đang chạy.** `startBallGame()` bật
   `handGestures`, `stopBallGame()` không tắt lại. Bộ đó có cử chỉ **hai tay để zoom**: hễ thấy
   hai vệt màu da trong khung (mặt + một bàn tay, hai bàn tay đặt trên bàn) là nó gọi
   `onZoom(ratio)`, và `applyGestures()` **ghi `panelSpan` mỗi khung hình**. Bấm cỡ nào cũng bị
   ghi đè trong một hai khung sau đó — "lúc đổi lúc không" là vậy. Giờ: thoát trò chơi là trả bộ
   nhận dạng về đúng trạng thái trước đó, và cử chỉ zoom **chỉ có tác dụng khi đúng hai tay đang
   trong khung và trò chơi đang tắt**.


1. **Trần 72° áp cho mọi panel web.** Nên 90 / 120 / 160 / 220 đều bị kẹp về đúng 72° — phần lớn
   lần bấm không đổi gì cả, chỉ khi đang xem video/ảnh/màn hình PC mới thấy đổi, nên nó trông như
   "lúc ăn lúc không". Giờ trần **chỉ áp cho trang của chính app** (`uiPanel`) — chỗ mà cả bàn nút
   phải nằm trong tầm kính; trang web, video, stream thì to bao nhiêu tuỳ người dùng. Khi cửa sổ
   trước mặt là trang menu, dòng thông báo nói rõ "trang menu giữ 72 độ".
2. **Đổi cỡ chạy luôn cả bộ sắp xếp.** `layoutWindows()` đặt lại `yawDeg` của mọi cửa sổ, nên cửa
   sổ đã ném sang trái bị nhảy về giữa — đúng cái "thay đổi ngu khiến giật lác". Giờ đổi cỡ gọi
   `applyPanelSizes()`: chỉ sửa bề rộng, khoảng cách, độ cong, **không dời gì cả**.
3. **Mỗi lần chạm cài đặt là dựng lại framebuffer hai mắt.** `setSetting()` gọi
   `applyLayoutSettings()` → `requestFboRebuild()`, tức hai lần cấp phát texture — kể cả khi chỉ
   đổi thời gian nhìn, hay khi bàn phím ảo tự rút dwell xuống 420 ms. Giờ chỉ `ss` (siêu lấy mẫu)
   mới dựng lại buffer; các khoá hình học mới sắp lại panel; còn lại không làm gì.

### Cuộn trang: như vuốt điện thoại, không phải nút

Nút cuộn mờ chèn vào trang đã **bỏ**. Nó nằm bên trong chính trang web nên che nội dung, trôi theo
trang, phải style mù.

Lần đầu tôi thay bằng cách **phát lại thao tác thành sự kiện chạm** (`ACTION_DOWN` → `ACTION_MOVE`
→ `ACTION_UP`) để Chromium tự lo quán tính. Sai: sự kiện chạm đi tới bất cứ thứ gì nằm dưới ngón,
và ở **đầu trang** — hoặc trên trang không cuộn được — Chromium trả lời bằng **overscroll**: cả
trang trượt theo ngón rồi nảy về. Đúng cái "nó kéo cái khung hiển thị xuống chứ không phải cuộn
trang".

Bây giờ cuộn **đặt thẳng `scrollTop` của đúng phần tử cuộn được**, và tìm phần tử đó bằng cách đi
từ điểm chạm ngược lên cha: một **ứng dụng web** thường cuộn ở một `div` bên trong chứ không phải ở
document. Kèm theo `OVER_SCROLL_NEVER` nên không còn nảy khung nữa. Đơn vị là **phần của chiều cao
chính phần tử đó**, nên không lệ thuộc tỷ lệ điểm ảnh hay mức zoom trang.

| Chế độ | Cách cuộn |
|---|---|
| **Chạm màn hình** | Giữ ngón trên mặt kính rồi vuốt: phần tử cuộn được dưới điểm nhìn đi theo ngón. Ấn mà không di là bấm như cũ (ngưỡng 1,2% chiều màn hình). Nhả ra thì **trôi tiếp rồi chậm dần** |
| **Nhìn giữ** | Hai **vùng cuộn** sáng lên ở mép trên/dưới panel trang web. Nhìn ~0,26 s là cuộn, giữ mắt thì cuộn tiếp mỗi 0,52 s, mỗi lần ~0,78 chiều cao khung, chạy mượt (`behavior:'smooth'`) |

Vùng cuộn được vẽ **trên đúng mặt cong của panel**, đúng dải mà phép kiểm tia nhìn coi là mép.
Chỉ hiện với **trang web thật** ở chế độ nhìn-giữ; trang của app vừa khít panel nên không có gì
để cuộn.

Phần trôi theo đà **do Java điều khiển** (tick 16 ms, hệ số 0,90) chứ không dùng
`requestAnimationFrame` trong trang: một trang đang bị chụp bằng `draw()` không chắc được cấp
khung động, và cái đà im lặng không chạy còn tệ hơn không có đà.

### Căn tay bằng cách đo, không phải bằng cách đoán

Ảnh camera có **tám** cách bị quay/lật (bốn góc quay × có gương hoặc không), và lật dọc chính là
"quay 180 + gương ngang" — nằm trong tám cái đó. Đoán từng cái bằng nút "Xoay tay 90" là tám lần
thử.

Nút **🎯 Căn tay (4s)** ở tab *Hướng nhìn*: trò chơi vẽ một **vòng tròn lệch hẳn khỏi tâm**, đặt
bàn tay vào đó, đếm 4 giây, app đọc vị trí vết da **trước mọi phép biến đổi** rồi hỏi đúng một câu:
trong tám cách, cách nào đưa vết da về đúng chỗ cái vòng tròn? Lệch khỏi tâm là điều kiện bắt buộc —
một bàn tay ở giữa khung thì cả tám cách đều đưa về giữa, không trả lời được gì (app nói thẳng và
yêu cầu làm lại). Kết quả lưu vào `handRot` + `handMirror`, và thông báo cho biết nó chọn gì.

Đã kiểm bằng mô phỏng: với cả **8/8** phép biến đổi thật, thuật toán tìm lại đúng phép đó, sai số 0.

### Không nhận diện lung tung nữa

Thêm hai lớp lọc, cùng một ý: **thứ đã ở đó từ trước không phải bàn tay**.

- **Trừ nền theo từng ô.** Mỗi ô lưới có một xác suất "ô này trông giống da" cập nhật dần (hằng số
  thời gian ~4 giây). Ô nào **lúc nào cũng** giống da thì đó là cái tường, cái cửa gỗ, cái sofa —
  và nó bị loại khỏi mặt nạ. Bàn tay thì đến rồi đi và có cử động, nên không bao giờ bị loại.
- **Vết chạm nhiều mép khung.** Bàn tay đi *vào* khung: nó chạm mép nó đi vào, cùng lắm thêm một mép
  bên cạnh. Thứ chạm **ba hoặc bốn** mép là cái nền phía sau.

### Nút tự bấm dù không ai chạm vào đâu

Thủ phạm là **cử chỉ nắm tay**. `HandTracker` là bộ dò vết màu da: "vết nhỏ lại" chính là cử chỉ
nắm tay — mà một bàn tay ra khỏi khung, một cái mặt quay đi, hay chỉ là ánh sáng đổi, đều làm vết
nhỏ lại. Nó gọi `onGrabClick()`, và cái đó bấm **thứ đang nằm dưới điểm nhìn**, bất kể chế độ bấm
là gì. Trò chơi quả bóng thì **bật nhận diện tay lên**, nên chơi một lần là camera cứ chạy và bộ dò
cứ bấm.

Tách làm hai công tắc:

| Công tắc | Việc |
|---|---|
| **Nhận diện tay** (`handGestures`) | Bộ theo dõi chạy — chỉ để **vẽ** và đo. Không bấm gì cả |
| **Nắm tay để bấm** (`handClick`) | Cho phép nắm tay bấm, và hai tay đổi cỡ màn hình. **Mặc định TẮT** |

Bộ theo dõi chạy không phải là sự đồng ý bị bấm. Trò chơi quả bóng cần cái thứ nhất; nó không cần
cái thứ hai. Cả hai cử chỉ cũng bị chặn hoàn toàn trong lúc trò chơi đang chạy.

### Cuộn trang: đi tiếp khi hết một khung cuộn

Bộ cuộn (script nhỏ chèn vào mọi trang) trước đây **chọn một phần tử** cuộn được rồi cuộn nó. Hết
phần tử đó là hết — mà trên web app hiện đại nội dung nằm trong khung cuộn con, nên "cuộn xuống là
kịch trang" đúng nghĩa: danh sách bên trong hết, còn trang phía sau không nhích.

Giờ nó giữ **cả chuỗi** khung cuộn dưới điểm đó, và khi một khung hết thì phần chuyển động còn lại
được tiêu vào khung tiếp theo ở ngoài. Đo trên trang có khung cuộn con lồng trong trang dài: khung
trong nhận đúng 300 px của nó, rồi khung ngoài chạy tiếp (68 → 142 → …) — không kẹt.

### Vuốt mà trang dính lên đầu, còn "cái gì trắng trắng" thì bị kéo

Bộ cuộn lấy **khung cuộn trong cùng** dưới điểm vuốt. Trên một trang mobile, cái trong cùng ở giữa
panel thường không phải nội dung: nó là dải banner, thanh chip, hay một lớp phủ — thường màu trắng
nhạt. Dựng lại đúng hình dạng đó và đo: **hai nhịp vuốt đầu tiên chạy hết vào dải banner (0 → 153 →
306) trong khi trang thật vẫn nằm nguyên ở 0**. Đúng cái "trang dính lên đầu màn hình, có cái gì
trắng trắng bị kéo xuống".

Giờ khung cuộn chỉ được ưu tiên nếu nó **to**: cao ít nhất 55% khung nhìn. Banner, thanh chip, danh
sách nhỏ đều không phải thứ một cú vuốt cả màn hình nhắm tới, nên chúng xuống cuối hàng và chỉ nhận
phần mà trang không dùng hết. Đo lại trên đúng trang đó: trang thật chạy ngay từ nhịp đầu
(122 → 245 → 367 → 490), banner đứng im ở 0; vuốt **ngang** trên thanh chip vẫn kéo được chip
(392); và khi trang đã hết thì banner vẫn nhận phần còn lại (147).

Thanh trạng thái của bảng điều khiển giờ in ra **đang cuộn cái gì** (`cuộn: BODY 0/3550, …`) — để
lần sau "không cuộn được" không còn phải đoán.

Hai điều nữa cùng lớp:

- **Không dùng `requestAnimationFrame`, không dùng `scrollBy({behavior:'smooth'})`.** Cả hai do
  compositor lái, mà WebView này được app vẽ bằng `View.draw()` vào texture nên có thể bị coi là
  "không compositing" — lúc đó chúng **không chạy gì cả**. Kiểm đúng trong trạng thái đó: bản dùng
  rAF cuộn được 0 px, bản dùng `setTimeout` cuộn đúng.
- Khi cả chuỗi đã hết mà vẫn cuộn xuống, script **gọi một nhịp `scroll`/`resize`** cho trang biết:
  nhiều trang tải thêm nội dung theo sự kiện đó. [Unverified] Trên m.youtube.com thử ở đây thì
  *không* làm nguồn tin dài ra — có thể do tab thử không compositing (IntersectionObserver không
  chạy), có thể do YouTube bỏ qua sự kiện tự sinh. Bản desktop của YouTube cuộn bằng document nên
  không gặp cảnh này.

### YouTube: bản mobile, và phóng to trang

Đường dẫn nhanh trỏ về **`m.youtube.com`** — nhưng chỉ đổi link là không đủ: `m.*` là **host dành
cho mobile**, hỏi nó bằng user-agent desktop thì nó chuyển hướng sang `www`. Nên mở link mobile
phải kèm **hỏi như một cái điện thoại**:

| Việc | Nút |
|---|---|
| Mở link dạng mobile | `openMobile(url)` — nút YouTube ở Mở nhanh và trên trần dùng cái này |
| Đổi qua lại desktop / mobile cho cửa sổ đang xem | **📱 Trang: desktop/mobile** ở tab *Cửa sổ* (tải lại trang, vì chính trang web quyết định) |
| **Phóng to / thu nhỏ trang** | **⊞ / ⊟** ở tab *Cửa sổ*, mỗi bước 10%, từ 50% đến 250%, nhãn hiện mức hiện tại |

Phóng trang dùng **CSS `zoom` trên phần tử gốc**, không dùng scale của WebView: scale của WebView
đánh nhau với cơ chế thu-vừa-bề-rộng vốn là thứ làm trang desktop vừa được panel, còn CSS zoom thì
dàn lại trang to hơn thật — đúng nghĩa "phóng to trang". Mức phóng được lưu và áp cho cả trang mở
sau. Đã kiểm: đặt zoom 1,4 thì tầm cuộn đổi từ 2791 → 2968 px và **cuộn vẫn chạy đúng, vẫn chuyển
tiếp qua khung ngoài** khi khung trong hết.

### YouTube: bản desktop

Các đường dẫn nhanh trỏ vào `www.youtube.com` / `www.facebook.com`, không phải `m.`. WebView vốn
đã khai user-agent desktop, nhưng `m.youtube.com` là host riêng cho mobile — gửi user-agent gì thì
nó vẫn ra bản mobile. Với `useWideViewPort` + overview mode, bản desktop được thu vừa bề rộng
panel; muốn chữ to hơn thì bấm **Cỡ màn hình** ở hàng nút dưới chân (trang web không còn bị chặn
72° nữa).

Thông báo khi đổi cỡ giờ in **bề rộng thật của cửa sổ đang xem** sau khi áp dụng
("Cỡ màn hình: IMAX (160 độ) - cửa sổ đang xem: 160 độ"), nên nếu còn thứ gì ghi đè thì nhìn là
biết ngay.

**Không xoá rồi tạo lại panel.** Panel web là một WebView thật đang giữ trang (và với stream là
một kết nối đang chạy) — xoá đi tạo lại là mất trang, mất phiên đăng nhập, mất kết nối, và tốn
một lần khởi tạo WebView. Đổi `spanDeg` là đủ: `Panel.ensureMesh()` thấy số khác là dựng lại lưới
đỉnh ngay khung sau. Vấn đề chưa bao giờ là ở chỗ dựng lưới, mà ở chỗ có kẻ ghi đè con số.

### Zoom camera, và âm lượng

**Âm lượng đã chuyển xuống hàng nút dưới chân** — một dải 6 nút (Tắt / 20 / 40 / 60 / 80 / 100)
ngay dưới lưới 3×3, chỗ tay với tới mà không phải quay đầu. Tab "Âm lượng" trên bảng sau vai đã
bỏ, bảng đó về lại 4 tab.

Dưới nó là **dải độ sáng** cùng hình dạng: **auto / 20 / 40 / 60 / 80 / 100**. Đặt trên
**window** (`WindowManager.LayoutParams.screenBrightness`) chứ không đổi cài đặt hệ thống — nghĩa
là nó **ghi đè tự động điều chỉnh độ sáng** suốt thời gian ở trong kính và giữ nguyên, không bị
phòng sáng phòng tối kéo lên kéo xuống giữa lúc đang xem. Bấm **auto** là trả lại cho hệ thống.
Mức đã chọn được lưu và áp lại mỗi lần vào VR.

- **Zoom camera** ở tab *Ảnh, camera*: cắt vùng đọc của cảm biến (`SCALER_CROP_REGION`) nên không
  tốn gì, ảnh chỉ mềm dần khi zoom sâu. Mỗi lần bấm ×1,3; nút thứ ba trả về x1 và hiện luôn mức
  tối đa máy cho phép. Máy nào không zoom số được thì nút nói thẳng. Mức zoom được lưu lại, mở
  camera lần sau vẫn giữ.
- **Âm lượng** ở hàng nút dưới chân: đặt thẳng âm lượng media của máy theo nấc — Tắt / 20 / 40 /
  60 / 80 / 100 %. Nấc gần mức hiện tại được tô sáng, nên dải này vừa là điều khiển vừa là đồng hồ.
  Thanh trượt cần kéo, mà kéo bằng mắt thì không kéo được — nên ở đây là các nấc bấm.

### "Tự chuyển" giờ áp cho cả video

`slideAuto` trước đây chỉ được đọc ở nhánh **ảnh**: video hết là `next()` chạy bất kể công tắc
nói gì, nên không có cách nào tắt tự động chuyển clip. Giờ cả hai nhánh đều đọc nó, và có nút
bật/tắt ngay ở tab *Ảnh, camera*. Tắt thì video hết cứ dừng ở đó, muốn sang clip khác thì bấm
**Ảnh sau**.

---

## 5b. Bàn tay thật, và trò chơi quả bóng

Camera sau + một bộ phân đoạn màu da (không có ML, không có thư viện ngoài) cho ra **mặt nạ bàn
tay** trên lưới 120×90. Trò chơi vẽ đúng cái mặt nạ đó: mỗi ô da là một hình vuông nhỏ đặt ở
khoảng cách ước lượng, nên **thứ chuyển động trước mặt bạn là hình bàn tay mà camera thấy** —
xoè ngón, nghiêng cổ tay, quay bàn tay đều thấy. Trước đây nó vẽ một hình vuông làm lòng bàn tay
với năm cái gạch làm ngón, chỉ dài ra ngắn lại theo độ mở: một cái sơ đồ bàn tay, không phải bàn
tay của bạn.

| Việc | Cách làm |
|---|---|
| Đánh / tâng bóng | Chạm bóng bằng **bất kỳ phần nào** của hình bàn tay — bóng bật đi theo hướng và tốc độ tay đang di chuyển |
| Cầm bóng | Nắm tay lại khi đang chạm bóng |
| Ném | Mở tay ra trong lúc đang vẫy |

Hình bàn tay được **làm mượt**, không còn là một rổ hình vuông:

- Mặt nạ đi qua **bộ lọc đa số 3×3, hai lượt**: ô nào có quá nửa số ô lân cận là da thì được lấp,
  ô lẻ loi thì bị xoá. Phân đoạn màu da trên lưới thô luôn ra rìa lởm chởm và lỗ rỗ giữa lòng bàn
  tay — đây là bước làm nó ra hình bàn tay.
- Mỗi ô được vẽ thành một **đĩa có rìa mềm** (shader `FS_BLOB`, `smoothstep` theo bán kính) và các
  ô **phủ lên nhau 2,1 lần cỡ ô**, nên phần giữa đặc của đĩa này che rìa của đĩa kia: chỉ còn đúng
  một đường bao ngoài, và nó mềm.
- Màu **da người** (`#DEAD8C`, sáng hơn 18% khi đang cầm bóng) chứ không lấy màu accent của theme
  — nó đứng thay cho bàn tay, không phải cho con trỏ.

Hai điều kiện để nó chạy được:

- **Nhận diện.** Ba lớp thay vì một cái hộp CbCr: **độ sáng** (da trong tối hoặc cháy sáng thì
  màu không còn nghĩa gì — để lọt là tường mờ và cửa sổ sáng thành "tay"), **hộp CbCr** rộng hơn
  một chút, và **Cr phải lớn hơn Cb** (da luôn nhiều đỏ hơn xanh; mặt xám và xám-xanh nằm trong
  hộp nhưng trượt điều kiện này, mà đó là phần lớn một cái phòng). Vùng chọn ra còn phải có hình
  dáng của bàn tay: không quá 62% khung hình, đặc ít nhất 22% hộp bao của nó, không phải một vệt
  dài.
- **Bám đúng tay bạn.** "Vết lớn nhất thắng" là lý do nó cứ trượt sang chỗ khác: một cái mặt, một
  cẳng tay, một cánh cửa gỗ đều lớn hơn bàn tay. Giờ tối đa 10 vùng được chấm điểm = diện tích ×
  (1 + 2,2 × mức gần vị trí tay ở khung trước) — có tay rồi thì nó giữ tay đó.
- **Vị trí.** Toạ độ ảnh đổi sang góc bằng **trường nhìn thật của lens**
  (`SENSOR_INFO_PHYSICAL_SIZE` + `LENS_INFO_AVAILABLE_FOCAL_LENGTHS`, hai số mọi máy camera2 đều
  công bố), không phải hai hằng số phỏng đoán như trước. Trục đổi chỗ theo đúng số vòng quay của
  mặt nạ.
- **Hướng ảnh camera.** Mặt nạ đọc thẳng từ các mặt phẳng YUV, tức là ảnh ở **hướng cảm biến**,
  nên số vòng quay cần dùng là `SENSOR_ORIENTATION` của chính lens đó (90 trên gần như mọi camera
  sau) — **không** phải `camRot` mà nền passthrough dùng (đường đó còn đi qua ma trận biến đổi của
  SurfaceTexture). Buộc nó theo `camRot` là lệch đúng một phần tư vòng: tay đưa vào từ **dưới**
  thì hình bàn tay mọc ra từ **mép phải**, tay vào từ **trái** thì nó mọc lên từ **dưới**. Giờ mặc
  định lấy theo cảm biến, và tab **Hướng nhìn** có thêm hai nút **Xoay tay 90** / **Lật tay ngang**
  cho máy nào báo số khác.
- **Có thấy tay hay không.** Khi không thấy, trò chơi vẽ một **khung** ở đúng chỗ nên đưa tay
  vào, kèm dòng nhắc. Một tính năng thử nghiệm mà không vẽ gì cả thì không phân biệt được với
  bản bị lỗi.

Còn một nguồn lệch **chưa bù**: camera sau nằm ở góc điện thoại, không nằm giữa hai mắt. Bàn tay
cách 0,5 m nhìn từ một điểm lệch 6-7 cm sẽ lệch khoảng 7-8 độ so với chỗ mắt thấy. Bù được thì cần
biết vị trí camera trên từng máy, nên tạm thời nó vẫn còn đó.

Độ sâu vẫn là phỏng đoán từ diện tích vết da (tay càng gần càng chiếm nhiều khung hình), nên va
chạm được xét theo **hướng** (phần tracker làm đúng) cộng một cửa sổ độ sâu rộng rãi. Ảnh phân
tích nay là 640×480 thay vì 320×240: cùng chi phí CPU (bộ phân loại đọc một điểm cho mỗi ô lưới)
nhưng viền bàn tay mịn hơn nhiều.

---

## 5c. Ảnh / GIF / mô hình 3D đè lên camera

Ở **màn hình chính**, mục **3b**: thêm tệp, tích chọn cái nào sẽ dùng. Trong kính, hàng nút dưới
chân có nút **Camera sau** — camera sau phủ cả màn hình và thứ đã tích nổi ở chính giữa; nút
**Đổi hình đè** chuyển sang cái kế tiếp trong danh sách.

| Loại | Hiển thị bằng |
|---|---|
| PNG / JPG / WEBP | Panel trong suốt, ảnh giữ đúng tỷ lệ, PNG giữ nền trong |
| GIF | Cũng panel đó — WebView vốn là trình duyệt nên **GIF tự chạy động**, không cần code |
| **`.glb` (glTF 2.0)** | **Một tệp mang cả hình khối lẫn texture.** Dựng bằng OpenGL, có texture, màu vật liệu, một nguồn sáng, tự quay chậm — **nên dùng cái này** |
| `.obj` (Wavefront) | Vẫn đọc được, nhưng không có vật liệu: một màu theo theme |

### `.glb` — một tệp, có texture

`.glb` là glTF 2.0 dạng nhị phân: một header, một khối JSON, một khối dữ liệu — hình khối, toạ độ
texture, **và ảnh texture nhúng luôn bên trong**. Đúng cái "nhét vào 1 file gì đó để nó hiển thị 3d
và có texture".

Bộ đọc viết tay, không thư viện (bộ phân tích JSON đã nằm trong framework: `org.json`).

| Đọc được | Bỏ qua |
|---|---|
| Mọi primitive tam giác của mọi mesh trong scene | Animation, skinning, morph target |
| `POSITION`, `NORMAL`, `TEXCOORD_0`; mọi kiểu thành phần + `byteStride` | Camera, đèn trong tệp |
| Phép biến đổi của node (matrix hoặc T/R/S), gộp thẳng vào đỉnh | Nén **Draco** (`KHR_draco_*`) |
| `baseColorFactor` + `baseColorTexture` (ảnh nhúng hoặc `data:`) | Texture/buffer nằm ở **tệp rời** — cả điểm là một tệp |
| Tự tính pháp tuyến mặt khi tệp không có `NORMAL` | Metallic/roughness, normal map |

Mô hình được **chuẩn hoá về hộp đơn vị** như `.obj`, nên tệp vẽ bằng milimét hay bằng mét đều ra
cùng cỡ. Primitive nhiều hơn 65 535 đỉnh được bung thành danh sách tam giác phẳng (GLES2 chỉ có chỉ
số 16 bit).

**Có tệp mẫu để thử ngay:**

```bash
py tools\make-sample-glb.py
```

Nó ghi `output/sample-cube.glb` — một khối lập phương có texture ô vuông bốn màu (mỗi góc một màu,
để nhìn là biết mặt nào là mặt nào). Script này cũng là **bộ kiểm** của trình đọc: nó tự đọc lại
tệp vừa ghi bằng đúng luật accessor/bufferView/stride mà `GlbModel.java` dùng và so từng số. Lần
chạy đầu nó **bắt được một lỗi thật**: khối JSON phải chèn thêm bằng **dấu cách**, không phải byte 0
— trình đọc giờ chấp nhận cả hai, vì có exporter làm sai.

Chi tiết đáng biết:

- Mô hình `.obj` được **chuẩn hoá về hộp đơn vị**, nên tệp vẽ bằng milimét hay bằng mét đều ra
  cùng cỡ. Có `vn` thì dùng, không có thì tự tính pháp tuyến mặt. Đa giác nhiều đỉnh được chia
  tam giác kiểu quạt. Trần 120 000 tam giác, quá thì cắt bớt và nói rõ.
- **Không đọc `.mtl`, không đọc texture** — mô hình hiện một màu có sáng tối. Đây là giới hạn có
  chủ ý: `.obj` là định dạng 3D duy nhất vừa là văn bản thuần vừa tự chứa, phù hợp với nguyên tắc
  "không phụ thuộc thư viện ngoài" của dự án.
- Quyền đọc tệp được **giữ lâu dài** (`takePersistableUriPermission`), nên lần sau mở app vẫn đọc
  được. Xoá khỏi danh sách thì quyền cũng được trả lại.
- Server nội bộ phục vụ ảnh **theo số thứ tự trong danh sách** (`/overlay?i=3`), không theo URI.
  Trang web mở trong kính cũng gọi được server này, và "cho tôi nội dung của URI bất kỳ mà app
  đọc được" không phải là thứ một trang web được phép hỏi.
- Nút **Điện thoại phát server** đã rời khỏi hàng nút dưới chân để nhường chỗ: bấm nó là thoát VR
  ngay, nên nó thuộc về màn hình chính — chỗ mà nó đưa bạn về.

---

## 5d. Giao diện: chọn từ danh sách, không phải một dãy nút

**Màn hình chính** (launcher) trước đây bày mọi lựa chọn thành dãy nút: 6 nút theme, 10 nút kiểu
không gian, 5 nút cỡ màn hình, 2 nút cách bấm — một bức tường chữ nhỏ mà chín phần mười là đáp án
sai. Giờ mỗi lựa chọn một-trong-nhiều là **một hàng bấm ra danh sách** (`AlertDialog` chọn đơn),
hiện sẵn cái đang dùng:

| Mục | Kiểu |
|---|---|
| Theme, Kiểu không gian, Cách bấm, Cỡ sẵn | Hàng → danh sách |
| Chiều hình ảnh (6 công tắc) | Hàng công tắc, đổi tại chỗ, **không dựng lại cả trang** như trước |
| Chế độ (4 nút) | Nút chính: đây là việc chính của màn hình này |
| Quang học, Stream | Thanh trượt, có số ở bên phải theo đơn vị thật |

Hình thức: thẻ bo góc 18 px, viền mảnh 1 px, tiêu đề mục chữ nhỏ giãn ký tự, nút chính tô màu
accent với chữ tự chọn trắng/đậm theo độ sáng của accent, nút phụ viền mảnh, có gợn sóng khi chạm.
Tất cả vẽ bằng code chứ không phải XML — palette nằm trong `Themes.java` để launcher, giao diện
trong kính và màu không gian VR không bao giờ lệch nhau.

Giao diện trong kính cũng đi theo: **tab dạng viên thuốc** thay vì tab kiểu thư mục, công tắc là
**hàng có nhãn bên trái và trạng thái BẬT/TẮT thành viên thuốc bên phải** (một dòng chữ
"... : TẮT" bị cắt đúng chỗ có câu trả lời), bo góc và viền dùng chung một bộ biến CSS.

---

## 5e. Lịch sử truy cập

Chữ nhỏ (13 px, cho xuống hai dòng), **4 cột × 3 hàng = 12 địa chỉ gần nhất** thay vì 6 địa chỉ
chữ to; địa chỉ dài bị cắt **ở giữa** (`vi.wikipedia.org/…/Trang_Chinh`) nên vẫn đọc được cả tên
miền lẫn phần cuối. Nút **🗑 Xoá lịch sử** nằm cùng hàng với tiêu đề — trước đây nó nằm dưới danh
sách, tức là chỗ dễ bị đẩy khỏi panel nhất. Trang tab trên trần cũng có 9 mục và một nút xoá
riêng.

---

## 5e. Đi lại trong VR (bật/tắt)

Nút **🚶 Đi lại trong VR** ở tab *Hướng nhìn*, kèm hai nút **Nhạy ít hơn / Nhạy hơn** (×0,2 đến ×4).
Mặc định **TẮT**.

Điện thoại không có cách nào biết nó **đang ở đâu**. Thứ nó có là **gia tốc tuyến tính** (gia tốc kế
đã trừ trọng lực, do chính hệ thống hợp nhất), và vị trí là cái đó tích phân **hai lần**. Hai lần là
vấn đề: một chút lệch chuẩn thành vận tốc, vận tốc thành mét trong vài giây. Không ai giải bằng cảm
biến — kính xịn giải bằng **camera (SLAM)**.

Nên đây cố tình là **nghiêng người, không phải đi bộ**:

| Lớp bảo vệ | Việc |
|---|---|
| Vùng chết 0,12 m/s² | Nhiễu cảm biến không thành chuyển động |
| Hãm vận tốc 2,6/s | Đứng yên là dừng trong ~1 giây, không trôi tiếp |
| Kéo về giữa 0,25/s | Sai số luôn tan dần; ~4 giây là về chỗ cũ |
| Kẹp ±0,75 m | Trường hợp tệ nhất là lệch nửa mét, không phải đi mất |

Mô phỏng đúng vòng lặp đó: một cú nghiêng (đẩy 0,3 s rồi phanh 0,3 s ở 2,5 m/s²) cho **11,8 cm** dịch
chuyển — trùng với 11,25 cm mà vật lý tính ra, tức phép tích phân đúng — và sau 2 giây đứng yên thì
về **1,2 cm**. Một cảm biến lệch chuẩn 0,05 m/s² bị vùng chết ăn hết (**0 trôi**); lệch tới 0,2 m/s²
suốt 10 giây thì đậu ở **26,7 cm** rồi dừng, chứ không chạy mất.

Cái này dùng được để **nghiêng nhìn quanh mép panel, nhô người xem gần hơn, lắc người thấy chiều
sâu**. Nó không dùng được để đi trong phòng, và tôi không định nói khác.

Kèm theo, phần bắt buộc phải sửa cùng: **phép kiểm tia nhìn** giờ nhận điểm mắt bất kỳ. Trước đây
nó giả định mắt nằm ở tâm hình trụ (`t = radius / |ngang|`); mắt lệch nửa mét là con trỏ chỉ vào
một nút trong khi mắt đang nhìn nút khác — ở 3 m thì nửa mét là khoảng 10 độ. Giờ nó giải phương
trình bậc hai tia–hình trụ thật. Kiểm bằng mô phỏng: **216/216** tia, dựng từ điểm mặt panel đã
biết, ở 4 vị trí mắt × 3 góc quay × 2 góc chúc, đều trả về đúng toạ độ điểm đó.

---

## 6. Theme và màu không gian

Chọn theme ở **màn hình chính** (hàng nút trên cùng) hoặc trong kính ở tab **Hiển thị**.
Theme đổi **cả ba nơi cùng lúc**: nút bấm ở launcher, giao diện web trong kính, và màu của
không gian VR bao quanh bạn.

| Theme | Tông |
|---|---|
| Midnight | Xanh navy + xanh dương (mặc định) |
| Carbon | Xám than + cam |
| Forest | Xanh rừng sâu + xanh bạc hà |
| Sunset | Tím than + hồng/cam |
| Ocean | Xanh biển sâu + cyan |
| Paper | Nền sáng, dùng khi phòng nhiều ánh sáng |

Bảng màu chỉ khai báo `accent` và `panel`; màu nền các nút trạng thái (chính/xanh/đỏ) được
**tính ra bằng cách trộn** trong `app.js`, nên thêm theme mới chỉ cần thêm một dòng trong
`Themes.java` là mọi thứ tự khớp.

**Màu không gian nền** chọn riêng ở thẻ "Màu không gian nền": chọn một màu để ép, hoặc
"Theo theme" để trả về màu gốc của theme.

### Mười kiểu không gian

Thay cho cái lưới cố định, chọn một trong mười kiểu nền — tất cả vẽ bằng shader, không có file
ảnh nào, và màu luôn lấy theo theme đang dùng:

| # | Kiểu | # | Kiểu |
|---|---|---|---|
| 1 | Lưới (như cũ) | 6 | Tinh vân |
| 2 | Trơn | 7 | Hoàng hôn (có vầng mặt trời) |
| 3 | Sao đêm | 8 | Sàn bàn cờ |
| 4 | Rạp phim (tối, viền sáng) | 9 | Chân trời phát sáng |
| 5 | Dải ngang | 10 | Neon dọc |

Chọn ở màn hình chính (mục **Kiểu không gian**) hoặc tab **Hiển thị**. Công tắc **Vẽ hoa văn**
tắt hết hoa văn, để lại nền gradient trơn.

Ở tab Nền: *Không gian theo theme* (có gradient + lưới), *Camera thật* (AR), hoặc *Màu đơn sắc*.

---

## 7. Chỉnh cho vừa kính

Mỗi kính Cardboard có thấu kính khác nhau. Chỉnh trong tab **Hiển thị** (hoặc màn hình 2D):

| Thông số | Ý nghĩa | Gợi ý |
|---|---|---|
| `panelSpan` | Bề rộng màn hình ảo tính bằng độ — **đây là nút phóng to**, 30–320° | xem bảng cỡ màn hình bên dưới |
| `panelDist` | Màn hình cách mắt bao xa | 2,5–4 m |
| `panelCurve` | 0 = phẳng, 1 = cong ôm quanh | 1 |
| `ipd` | Khoảng cách hai đồng tử | đo thật, thường 0,060–0,068 |
| `fov` | Trường nhìn dựng hình | 82° |
| `k1`, `k2` | Hệ số bù méo thấu kính | tăng dần đến khi đường thẳng hết cong |
| `lensScale` | Thu ảnh sau khi bù méo để không mất góc nhìn | 0,72 |
| `lensCx` | Tâm thấu kính trái/phải | 0,5, lệch thì chỉnh |
| `ss` | Siêu lấy mẫu — nét hơn nhưng nặng máy | 1,15 (máy yếu để 0,9) |

Cách chỉnh nhanh: mở một trang có nhiều đường kẻ thẳng, tăng `k1` đến khi các đường ở rìa
thẳng lại, rồi chỉnh `lensScale` cho ảnh vừa khít tầm nhìn.

### Giao diện không bị phóng to theo, và không bị cắt

Cỡ màn hình ảo chỉ áp cho **nội dung** (video, ảnh, màn hình PC). Các trang giao diện (trang chủ,
bảng điều khiển, bảng dưới chân) bị chặn theo **trường nhìn thật đang dựng**: app tự tính góc
nhìn ngang từ `fov` và tỷ lệ màn hình, rồi giới hạn bảng nút ở 72% và trang web ở 82% góc đó.
Máy 20:9 dựng khoảng 88° nên bảng nút rộng ~62°; máy 16:9 chỉ dựng ~75° nên bảng tự co lại
~54°. Nhờ vậy hai mép panel không bao giờ rơi ra vùng thấu kính cắt mất — trước đây panel rộng
78° trên máy 16:9 là mất luôn cột nút ngoài cùng.

### Vì sao giao diện từng bị cắt mất hai phần ba

Panel là một WebView vẽ vào texture. **Viewport CSS của WebView bằng cỡ texture chia cho tỷ lệ
điểm ảnh của máy** — texture 1280 px trên máy 3x chỉ là viewport rộng 427 px. Các trang lại khai
`<meta viewport width=1280, initial-scale=1>`, nên trình duyệt dàn trang rộng 1280 px và chỉ hiện
**một phần ba bên trái, một phần ba bên trên**; phần còn lại không cách nào tới được vì trang cũng
khai `overflow:hidden`. Cuộn xuống thì lại càng trắng màn hình: trang chỉ cao đúng bằng viewport,
cuộn quá là ra vùng rỗng.

Bây giờ mọi trang khai `width=device-width` (viewport dàn trang = viewport hiện ra, trình duyệt
không thể cắt gì nữa) rồi gọi `VRX.fit(900)`: toàn bộ nội dung nằm trong một khung logic rộng
đúng 900 px, được thu/giãn về đúng viewport thật, cao đúng theo tỷ lệ panel. Cùng một layout trên
mọi máy, không có gì phải cuộn. Nếu nội dung vẫn không vừa (nhãn dài xuống ba dòng chẳng hạn),
`fit` tự thu nhỏ cả trang thêm một bậc thay vì cắt.

Kèm theo:

- **Bảng điều khiển** chia làm 4 tab (Cửa sổ / Hướng nhìn / Ảnh, camera / Màu sắc), 4 nút một
  hàng thay vì 6 — mỗi nút ~15° × 12°, nhìn giữ rất dễ trúng.
- **Thư viện** xếp 4 × 2 = 8 ảnh một trang thay vì 5 × 3 = 15 con tem.
- Nút cuộn mờ ở cạnh phải có thêm **← →** cho trang rộng, và mọi lệnh cuộn đều bị **kẹp trong
  document** nên không bao giờ cuộn ra chỗ trắng.
- **Cuộn khi nhìn mép trên/dưới** chỉ còn tác dụng trên trang web thật; trên trang của app nó
  từng làm hàng nút trên cùng không bấm được.

### Cỡ màn hình ảo

Ở màn hình chính, mục **Độ to màn hình ảo**: bấm một mức có sẵn → số đó **điền vào ô nhập**
→ sửa tay thêm bao nhiêu tuỳ ý rồi bấm **Áp dụng độ to**. Trong kính, tab **Hiển thị** có
đúng dãy nút đó cộng nút −/+ để chỉnh tiếp.

| Mức | Độ | Cảm giác |
|---|---|---|
| Làm việc | 70 | như màn hình máy tính trước mặt |
| Lớn | 90 | như TV lớn trong phòng khách |
| Rạp phim | 120 | như màn hình rạp |
| IMAX | 160 | màn cong khổng lồ |
| Bao quanh | 220 | ôm gần hết tầm nhìn |

Giới hạn 320° là giới hạn hình học: panel nằm trên hình trụ quanh người, quá mức đó thì
hai mép bắt đầu gặp nhau sau gáy.

### Viền màn hình

Mặc định màn hình ảo có viền sắc như một cái màn hình thật. Đổi được ở ba nơi: màn hình chính
(mục **6. Độ to màn hình ảo**), tab **Hiển thị → Kích thước màn hình ảo** trong kính, và tab
**Màu sắc** trên bảng điều khiển (chỗ này với tới được trong lúc đang xem, nên chọn ở đây là
nhìn thấy ngay hình mình đang đổi).

| Kiểu | Trông thế nào | Có ăn vào hình không |
|---|---|---|
| Sắc nét | Hình chữ nhật cứng, như cũ | — |
| Mờ dần vào không gian | Mép hình tan dần vào nền | Có: dải mép trở nên trong suốt dần |
| Bo góc, viền mềm | Bốn góc bo tròn (bán kính = độ rộng viền), mép hơi mềm | Chỉ ở bốn góc |
| Tối dần về viền | Vẫn đặc, tối dần ra mép (vignette) | Không mất, nhưng mép tối |
| Quầng sáng ngoài viền | Hình nguyên vẹn; màu ở mép toả ra ngoài rồi tắt dần | Không |

**Độ rộng viền mềm** tính theo % chiều cao màn hình (1–25, mặc định 6) và rộng bằng nhau ở cả
bốn cạnh. Viền chỉ áp cho **màn hình**: desktop máy tính, video, ảnh, trang web. Các bảng nút
(bảng điều khiển, hàng nút dưới chân, thẻ trạng thái) và hình đè lên camera luôn giữ viền sắc —
nút mà mờ ở mép là nút không đọc được.

Cách làm: panel có shader riêng (`VS_PANEL` / `FS_PANEL_*`) nhận thêm toạ độ **trên chính tấm
panel** (0..1), tách khỏi toạ độ texture — viền thuộc về màn hình chứ không thuộc về phép
lật/cắt của hình bên trong. Kiểu quầng sáng thêm một vòng lưới **bên ngoài** hình; toạ độ
texture bị kẹp về 0..1 nên vòng đó lặp lại hàng điểm ảnh ngoài cùng, và nó nằm lùi ra sau 0,4%
để phần gần như trong suốt của nó không thắng depth test với mép cửa sổ bên cạnh.

`output\edge-styles.png` là ảnh chụp cùng một góc màn hình với đủ 5 kiểu (độ rộng 10%), chụp
trên Redmi Note 8.

---

## 8. Kiến trúc

**Android** — không dùng thư viện ngoài, chỉ framework:

| Thành phần | Vai trò |
|---|---|
| `VrRenderer` | Dựng cảnh 2 lần vào FBO, warp barrel + sai sắc cho từng mắt |
| `Panel` | Màn hình ảo nằm trên hình trụ quanh người; hit-test tia nhìn bằng toán hình trụ |
| `HeadTracker` | `GAME_ROTATION_VECTOR` → ma trận view; căn chỉnh lưu **toàn bộ** hướng xoay |
| `WebPanelSource` | WebView thật vẽ vào `SurfaceTexture`; gaze được phát lại thành `MotionEvent` thật nên web nào cũng chạy đúng |
| `StreamSource` | Nhận từng access unit H.264 (UDP, hoặc TCP) → `MediaCodec` phần cứng → thẳng vào texture panel |
| `UdpVideoReceiver` | Ghép datagram thành khung theo thứ tự, xin lại gói mất, bỏ khung quá hạn |
| `MediaSource` | Ảnh → texture 2D; video → `MediaPlayer` → OES texture |
| `CameraSource` | Camera2 → OES texture dùng làm nền AR |
| `PhoneHost` | Máy này làm server: MediaProjection + MediaCodec + phát cho nhiều máy xem |
| `HostService` | Foreground service giữ luồng phát sống khi ra khỏi app |
| `HostActivity` | Màn hình bật/tắt phát, hiện IP và số máy đang xem |
| `LocalServer` | HTTP loopback phục vụ giao diện trong kính + API thư viện ảnh |
| `VrBridge` | Toàn bộ lệnh mà giao diện web gọi được xuống native |

**PC server** — thư viện chuẩn Python + ffmpeg (+ `pyaudiowpatch` cho tiếng):

```
client -> server : 1 dòng JSON handshake (có "udp":<cổng UDP điện thoại đang nghe>),
                   rồi các gói [4 byte độ dài][JSON điều khiển]
                   (kể cả {"t":"nack","s":[...]} và {"t":"ping"} 2 lần/giây)
server -> client : 1 dòng JSON trả lời ("udp":true, "udp_sid":N, "au":true), rồi luồng gói TCP
                     [1 byte loại][4 byte độ dài][dữ liệu]
                     loại 1 = video, MỘT access unit H.264 Annex-B (chỉ khi không dùng UDP)
                     loại 2 = audio PCM s16le interleaved
video qua UDP    : mỗi datagram = [16 byte header][<= 1200 byte của khung]
                     u8 0x56 | u8 cờ (bit0 = keyframe) | u16 session id | u32 số thứ tự gói
                     u32 số khung | u16 vị trí trong khung | u16 số gói của khung
dò tìm           : UDP broadcast "VRCENTURY?" cổng 47811 (app phát trên MỌI card mạng,
                   kể cả card USB tethering)
```

Tham số hay dùng:

```bash
py server.py --monitor 1
```

```bash
py server.py --region 0,0,1920,1080 --no-cursor
```

```bash
py server.py --no-input
```

```bash
py server.py --list-audio
```

### Đóng gói thành file EXE

Chạy `pc-server\build-exe.bat`. Nó tạo `.venv`, cài PyInstaller + pyaudiowpatch, rồi xuất ra:

```
pc-server\dist\
├── VRCenturyServer.exe    ~7 MB, đã nhúng sẵn Python + audio backend
├── bin\ffmpeg.exe         ~98 MB (chép từ pc-server\bin nếu có)
└── gamepad_map.json       sửa được, để cạnh exe
```

Chép nguyên thư mục `dist\` sang máy Windows khác là chạy được — **máy đó không cần cài
Python, không cần cài ffmpeg, không cần cài gì cả**.

---

## 9. Icon

Icon (kính VR hai mắt kính xanh trên nền navy, kèm cung 360°) được vẽ bằng code trong
`tools/make-icons.py`, không phải file ảnh rời — sửa màu hay hình dạng thì sửa script rồi chạy lại:

```bash
pc-server\.venv\Scripts\python tools\make-icons.py
```

Script xuất ra:

- `android-app/.../res/mipmap-{m,h,xh,xxh,xxxh}dpi/ic_launcher.png` + bản `_round` + bản
  `_foreground` cho adaptive icon (Android 8+), kèm `mipmap-anydpi-v26/*.xml`.
- `pc-server/icon.ico` gồm 7 kích thước 16→256 px, được `build-exe.bat` nhúng vào EXE.

Cần Pillow: `python -m pip install pillow`.

---

## 10. Hạn chế đã biết

- **Micro của điện thoại không truyền ngược về PC** — luồng tiếng chỉ một chiều (PC → điện thoại).
- **Không có 6DoF thật.** Điện thoại không có định vị vị trí. Có chế độ **Đi lại trong VR**
  (mục 5e) dựng vị trí bằng tích phân gia tốc, đủ để nghiêng người nhìn quanh vài chục centimét —
  nhưng nó trôi, nên bị hãm và kéo về giữa, và không thể dùng để đi lại trong phòng. Muốn 6DoF
  thật thì phải có SLAM bằng camera, và đó là một dự án khác.
- **Panel nằm trên hình trụ đứng**, có thể dịch lên/xuống chứ không nghiêng theo trục ngang.
  Đây là lựa chọn có chủ ý để hit-test tia nhìn chính xác tuyệt đối và rẻ.
- **Trễ stream**: phần ở máy tính đã rút xuống (xem "Trễ nằm ở đâu" ở mục 3). Phần còn lại là
  đường truyền: cáp USB (USB tethering) không có sóng nên ổn định nhất; Wi-Fi nên là 5 GHz,
  2,4 GHz sẽ giật. Giảm `streamW/streamH` hoặc bitrate nếu dòng trạng thái báo mất gói nhiều.
- **Điều khiển chuột/phím chỉ hoạt động trên Windows** (dùng `SendInput`). Trên Linux server
  vẫn stream được nhưng phần input bị tắt. Khi **điện thoại làm server** thì không có input
  ở cả hai chiều — Android không cho phép.
- Khi điện thoại làm server, **màn hình máy phát phải sáng**; khoá màn hình là hình đứng lại.
- Một số trang web chặn hiển thị trong WebView hoặc yêu cầu DRM (Netflix, Disney+) sẽ không
  phát video được — đây là giới hạn của DRM, không phải lỗi app.
