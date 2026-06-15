# hs156-util-android

Holy Stone **HS156** ドローンの平文 WiFi プロトコルを Android アプリ化したもの。
[`re-hs156`](https://github.com/yuiseki/re-hs156) の Python スクリプト（GPS テレメトリ受信 → 時刻同期 → 撮影 → EXIF GPS 焼き）を
そのまま Kotlin/Android に移植し、ドローンを飛ばす現場で Ubuntu / Raspberry Pi を起動せずに使えるようにする。

## ⚠ 安全 / Disclaimer

- 送信するのは **keepalive / 時刻同期(cmd=4) / 撮影(cmd=0x13) のみ**。
  マニューバー系（スティック `0x6801` / 離陸 / モーター）は一切実装していない。**飛行制御を足さないこと。**
- 教育・相互運用性のための実装。自分が所有する機体・自分のネットワークでのみ使用すること。
- 専有バイナリ（APK/.so）は含まない。プロトコルは自身で解析した公開記録（冒頭リンク）に基づく。

## 動作（3 画面）

1. **① Wi-Fi 接続** — 人間が端末の設定から `HolystoneFPV-…`（オープン）に手動接続する。
   アプリは現在の SSID を 2 秒ごとにポーリングし、`HolystoneFPV-` で始まれば自動で次へ。
2. **② 疎通確認** — プロセスをドローン Wi-Fi に bind し、`192.168.0.1:8060` への TCP 接続を試す。
   成功すれば自動で次へ、失敗すれば再試行ボタン。
3. **③ GPS & 撮影** — UDP 50000 で GPS テレメトリ（緯度経度 / 衛星数 / fix）を表示しつつ、
   選択した間隔（**5 / 15 秒**）で連続撮影。各撮影で fix があれば EXIF GPS を焼く。
   - 「fix 無しは撮影をスキップ」スイッチ（既定 ON）で、fix が外れている間は撮らずに記録だけ残す。
   - 撮影カウントダウンは 3/2/1 秒前に振動（ブブブッ→ブブッ→ブッ）、撮影の瞬間に振動＋シャッター音。
   - 「撮影開始」から「停止 / Wi-Fi 切断 / 画面離脱」までを 1 セッションとして扱う。

## Android 固有の要点

- **ネットワーク bind**: ドローン AP はインターネットを持たないため、`ConnectivityManager.bindProcessToNetwork()`
  で通信を Wi-Fi に固定する（Linux 版の policy routing 相当）。`WifiBinder` が担当。
- **SSID 読み取り**: Android 10+ では接続中 SSID の取得に位置情報権限（`ACCESS_FINE_LOCATION`）と
  端末の位置情報 ON が必要。起動時に権限を要求する。
- **撮影画像の保存先**: アプリ専用領域にセッション単位で保存（権限不要）。
  `Android/data/net.yuiseki.hs156util/files/Pictures/yyyy-MM-dd/NNN/hs156_photo_<JST>.jpg`
  （`NNN` は日付ごとの連番）。各セッションに撮影記録 `session.log` も残す。
- **EXIF**: `androidx.exifinterface.ExifInterface` で緯度経度・GPS 日時・MapDatum・UserComment を書き込む
  （`exiftool` 不要）。

## ビルド

```bash
./gradlew :app:assembleDebug
# 端末を USB 接続して
./gradlew :app:installDebug
```

- compileSdk / targetSdk = **35 (Android 15)**, minSdk = 29
- Gradle 8.13 / AGP 8.11 / Kotlin 2.2.10 / Jetpack Compose (Material3)

## 構成

```
app/src/main/java/net/yuiseki/hs156util/
├── MainActivity.kt          Compose ホスト + 位置情報権限の要求 + 画面ルーティング
├── MainViewModel.kt         状態機械 (WIFI → PING → CAPTURE) + 撮影/セッション制御
├── Feedback.kt              カウントダウンの振動 + シャッター音
├── drone/
│   ├── Hs156Protocol.kt     プロトコル定数とエンコード/デコード
│   └── DroneClient.kt       UDP GPS ループ / 時刻同期 / 撮影 / EXIF 焼き
├── net/
│   └── WifiBinder.kt        Wi-Fi 監視 + プロセス bind + SSID 取得 + 疎通プローブ
└── ui/
    └── Screens.kt           3 画面の Compose UI

scripts/                     撮影後のオフライン処理 (PC 上)
├── pull-sessions.sh         端末からセッションを吸い出す (adb)
├── build-ortho.sh           写真から OpenDroneMap でオルソ生成 (GPS タグ付きを自動選別)
└── build-ortho-z.sh         同上をメモリの大きいリモートホストで実行
```

## 既知の制限

- 機体カメラは -90°(下向き) + 120° 超広角のため真の nadir は撮れず、オルソ化では平面は鮮明・垂直構造は崩れる。
- `data_len=0`（JPEG 非返却で SD 保存のみ）構成の機体では JPEG を受け取れずログに記録のみ。
- 高解像なオルソには横移動しながら隣写真と 7〜8 割重ねる撮影が必要（定点ホバリングでは密再構成が伸びない）。

## License

MIT License — see [LICENSE](LICENSE).
