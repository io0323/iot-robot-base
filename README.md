# ミマワリ（iot-robot-base）

室内を自走して決めた地点を見回り、写真と温湿度を記録して出発点へ戻るロボットと、そのスマホアプリです。本体は Raspberry Pi 4、アプリは Kotlin Multiplatform で作ります。

今は、機材を使わずにシミュレーターで開発しています。**まだロボットは走りません。**

## 今できること、できないこと

| できること（P1） | まだできないこと |
| --- | --- |
| 本体の3プロセスと仮想の部屋を起動する | 走行、安全判定、緊急停止の解除（P2） |
| `GET /v1/info` と、5 Hz の `status` を受け取る | ペアリング、操縦権、操縦画面（P2） |
| 緊急停止を送る（behavior が固まっていても届く） | アクションの再生と編集（P3） |
| 通信断とプロセス停止を起こして、状態の変化を見る | 映像、巡回、履歴（P4） |
| 「接続していません」と表示するアプリをビルドする | 実機での動作（P6） |

まだない機能は、呼ぶと `INVALID_STATE` か `BACKEND_UNAVAILABLE` を返します。モーターの出力は常に0で、監視回路への心拍も出しません。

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
| `app/` | スマホアプリ（`domain`、`data`、`presentation`、`androidApp`、`iosApp`） |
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
```

`make sim-up` は、開発用のトークンを `simulator/.env` に作ります。このファイルはコミットされません。

| 接続先 | 公開する範囲 | 内容 |
| --- | --- | --- |
| `http://<開発機>:8080` | 同じ LAN | 本体の API |
| `http://127.0.0.1:8090` | 開発機だけ | 部屋の状態（`/state`）と故障の操作（`/faults`） |

```bash
curl http://127.0.0.1:8080/v1/info
curl http://127.0.0.1:8090/state
curl -X POST http://127.0.0.1:8090/faults \
  -H 'Content-Type: application/json' -d '{"command": "proc.stop behavior"}'
```

故障のコマンドは `net.drop`、`proc.stop <名前>`、`proc.kill <名前>` です。名前は `motiond`、`behavior`、`api` のどれかです。`proc.stop` で固めたプロセスは、実機の systemd と同じく、motiond は1秒、ほかは10秒で落とされて再起動します。

## 開発

| コマンド | 内容 |
| --- | --- |
| `make check` | 生成物の更新漏れ、静的解析、単体テスト、契約テスト |
| `make gen` | `protocol/` から3言語の定数とテスト用データを作る |
| `make android-app` | Android のデバッグ版 |
| `make ios-framework`、`make ios-app` | iOS シミュレーター用のフレームワークとアプリ |

上限値や時間を変えるときは `protocol/constants.json` を直し、`make gen` を実行します。生成されたファイルは手で直しません。

## 安全について

- 通信は暗号化していません。来客用や公共の Wi-Fi では使わないでください。
- シミュレーターの合格は、実機の安全を示しません。実機の安全は P6 以降に、回路と停止距離を測って確かめます。
