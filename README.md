# ミマワリ（iot-robot-base）

室内を自走して決めた地点を見回り、写真と温湿度を記録して出発点へ戻るロボットと、そのスマホアプリです。本体は Raspberry Pi 4、アプリは Kotlin Multiplatform で作ります。

今は、機材を使わずにシミュレーターで開発しています。走るのは仮想のロボットだけで、**実機ではまだ動きません。**

## 今できること、できないこと

| できること（P5a まで） | まだできないこと |
| --- | --- |
| Android と iOS のアプリから、仮想のロボットを登録して操縦する（前進、後退、旋回、首） | iPhone の実機での確認。iOS はシミュレーターでだけ確かめている |
| 障害物、段差、傾き、通信断などで止まり、人が確認するまで止まり続ける | 実機での動作（P6）。本物のカメラとセンサーも含む |
| 緊急停止と解除（behavior が固まっていても止まる） | 映像の録画、音声、外出先からの視聴 |
| 端末の登録と解除、1台だけが持つ操縦権 | |
| 故障を起こし、止まるまでの時間と距離を測る | |
| アプリで、標準の5種と自作のアクションを再生、中断、複製、編集、保存、削除する | |
| アプリで巡回のルートを決めて走らせ、記録と写真を見る | |
| 仮想のカメラの映像を見ながら操縦する。映像が止まっても、操縦と緊急停止は続く | |

目と音は、動かす代わりに、時刻と名前をログに残します。


## 構成

```text
アプリ ──WebSocket / HTTP──> robot-api ──control.sock──> behavior
                                │                            │
                                └──safety.sock──> motiond <──┘ motion.sock
                                                     │
                                          SimHal ──> 仮想の部屋
```

| フォルダ | 内容 |
| --- | --- |
| `protocol/` | 通信仕様（JSON Schema）、上限値と時間（`constants.json`）、共通の入力例 |
| `robot/motiond/` | 走行と安全を受け持つ C++ のプロセス |
| `robot/behavior/`、`robot/api/`、`robot/common/` | 動作の決定、アプリの受付、共通の処理（Python） |
| `simulator/` | 仮想の部屋と、故障を起こす操作 |
| `app/` | スマホアプリ（`domain`、`data`、`presentation`、`androidApp`、`iosShared`、`iosApp`） |
| `docs/` | 設計書、決定の記録、未決の論点 |

## 準備

| 使うもの | 版 |
| --- | --- |
| Python | 3.13 |
| CMake、Ninja、C++17 のコンパイラ | CMake 3.25 以上 |
| JDK | 17 以上。Apple シリコンの Mac では ARM 版 |
| Android SDK | Platform 37.1（初回のビルドで入る） |
| Docker | Compose v2 |
| Xcode（iOS だけ） | 27 |

Android SDK が標準と違う場所にある場合は、`ANDROID_HOME` を設定します。

## シミュレーター

```bash
make sim-up      # 起動。初回はイメージの作成に数分かかる
make sim-down    # 停止
make sim-smoke   # 作り直して起動し、短い結合試験をして止める
make sim-faults  # 故障の試験 F-01〜F-11（約5分）。FAULTS="F-01 F-03" で選べる
make sim-actions # アクションの保存、再生、中断の試験（約3分）。ACTIONS="P3a-05" で選べる
make sim-patrol  # 巡回と記録の試験。PATROL="E-05" で選べる
make sim-video   # 映像の試験（約20分）。VIDEO="E-10 P4c-04" で選べる
make sim-qr      # ペアリング用の QR コードを端末に表示する。HOST=<アドレス> で接続先を指定
```

開発用のトークンを `simulator/.env` に、ペアリングの秘密の値を `simulator/.pairing.secret` に作ります。どちらもコミットされません。QR コードには秘密の値が入っているので、画面の写真を共有しないでください。登録できるのは、本体の起動から10分以内です。

故障の試験は時間を測るので、ほかの重い処理を止めてから実行します。motiond のログから、開発機の停止による周期の超過が原因と確かめられた失敗だけ、2回までやり直し、その回数を出します。

| 接続先 | 公開する範囲 | 内容 |
| --- | --- | --- |
| `http://<開発機>:8080` | 同じ LAN | 本体の API |
| `http://127.0.0.1:8090` | 開発機だけ | 部屋の状態（`/state`）、直近60秒の走行の記録（`/trace`）、故障の操作（`/faults`）、ロボットの置き直し（`/reset`） |

```bash
curl http://127.0.0.1:8080/v1/info
curl http://127.0.0.1:8090/state
curl -X POST http://127.0.0.1:8090/faults \
  -H 'Content-Type: application/json' -d '{"command": "proc.stop behavior"}'
```

| 故障のコマンド | 元に戻すコマンド | 内容 |
| --- | --- | --- |
| `net.drop` | なし（つなぎ直す） | アプリとの通信を切る |
| `proc.stop <名前>`、`proc.kill <名前>` | なし（自動で再起動） | プロセスを固める、落とす。`motiond`、`behavior`、`api` |
| `cliff.set <位置>` | `cliff.clear` | 段差。`front_left`、`front_right`、`rear_left`、`rear_right` |
| `tilt.set <角度>` | `tilt.set 0` | 傾き（度） |
| `range.fault <位置>` | `range.clear` | 距離センサーの故障。`front_left`、`front_right`、`rear` |
| `wheel.jam <左右>` | `wheel.free` | 車輪の固着。`left`、`right` |
| `battery.set <電圧>` | `battery.set 7.8` | 電池の電圧（V） |
| `power.cut` | `power.restore` | 物理ボタンによる駆動電源の遮断 |

`proc.stop` で固めたプロセスは、実機の systemd と同じく、motiond は1秒、ほかは10秒で落とされて再起動します。

## アプリ（Android）

```bash
make sim-up
make android-app   # app/androidApp/build/outputs/apk/debug/ に APK ができる
```

| 端末 | 登録のしかた |
| --- | --- |
| 実機（開発機と同じ Wi-Fi） | `make sim-qr HOST=<開発機のアドレス>` の QR コードを、「新しいロボットを登録する」から読み取る |
| エミュレーター | 下のコマンドで作った文字列を、「開発用」の欄に貼り付ける。秘密の値を含むので、共有しない |
| iOS シミュレーター | 同じ文字列の `10.0.2.2` を `127.0.0.1` に変えて、「開発用」の欄に貼り付ける |

```bash
echo "robot-base://pair?id=robot-base-01&host=10.0.2.2&port=8080&s=$(cat simulator/.pairing.secret)"
```

「確認しました」、「操縦を始める」の順に押し、左のスティックで走らせます。止まった後は、理由を確認するまで動きません。

貼り付け欄と、`10.0.2.2`、`127.0.0.1` への接続は、デバッグ版にだけあります。シミュレーターは mDNS を出さないので、「同じWi-Fiのロボット」には表示されません。

## 開発

| コマンド | 内容 |
| --- | --- |
| `make check` | 生成物の更新漏れ、静的解析、単体テスト、契約テスト、アクションの網羅率（85%以上） |
| `make cov-cpp` | motiond の `core` の分岐の網羅率（90%以上、安全判定は100%） |
| `make gen` | `protocol/` から3言語の定数とテスト用データを作る |
| `make android-app` | Android のデバッグ版 |
| `make app-e2e` | アプリの通信の部分と、シミュレーターの結合試験 |
| `make ios-app` | iOS シミュレーター用のアプリ。デバッグ版と公開用を作り、公開用に開発用の機能がないことを調べる |
| `make ios-test` | 共通の試験を、iOS シミュレーターで動かす |
| `make ios-e2e` | 登録、操縦、緊急停止、再接続、巡回、アクションを、iOS シミュレーターの画面から通す。専用の `robot-base-test` を作って使う |

上限値や時間を変えるときは `protocol/constants.json` を直し、`make gen` を実行します。生成されたファイルは手で直しません。

## 安全について

- 通信は暗号化していません。来客用や公共の Wi-Fi では使わないでください。
- シミュレーターの合格は、実機の安全を示しません。実機の安全は P6 以降に、回路と停止距離を測って確かめます。
