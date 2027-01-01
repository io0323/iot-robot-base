# 見回りロボット 詳細設計書

2026年12月29日

詳細設計は5つのファイルに分け、実装のフェーズごとに必要なファイルだけを読めるようにしています。

| ファイル | 内容 | 使うフェーズ |
| --- | --- | --- |
| [1. 通信仕様](31-protocol.md) | WebSocket、HTTP、プロセス間通信 | P1〜P5 |
| [2. motiond](32-motiond.md) | 走行制御、安全判定、計測 | P2 |
| [3. behaviorとrobot-api](33-behavior-api.md) | 巡回、帰還、マーカー、アクション、受付 | P2〜P4 |
| [4. アプリ](34-app.md) | 型、接続、画面、権限 | P2〜P5 |
| [5. データ・運用・テスト](35-data-ops-test.md) | テーブル、設定、起動、シミュレーター、試験 | P1〜P5 |

## 計算で確かめて変えた点

| 項目 | 確認の結果 | 決定 |
| --- | --- | --- |
| マーカーを探す角度 | 60度刻みは1周30.8秒で、30秒の制限を超える | 120度刻み。1周16.6秒 |
| 速度制御の初期値 | 0.3 m/sの指令に対し、最大0.337 m/s、落ち着いた後は0.301〜0.303 m/s | kp 1.2、ki 6.0、kff 1.43 |
| マーカーへの接近 | 3 mから11.5〜13.2秒、停止位置は51〜52 cm | 近づき方の式と係数を採用 |

モーターは時定数0.15秒、最高0.70 m/sの仮のモデルです。実機では調整手順に沿って決め直します。

## 使う版

2026年12月29日に公開元で確認した安定版です。P1の最初に組み合わせてビルドし、通った版を`libs.versions.toml`と`requirements.lock`に固定します。

| 対象 | 版 |
| --- | --- |
| Kotlin | 2.5.0 |
| Compose Multiplatform | 1.13.0 |
| Ktor | 3.6.3 |
| Koin | 4.2.2 |
| kotlinx.coroutines、serialization、datetime | 1.11.0、1.13.0、0.9.1 |
| Room | [3.0.2](https://developer.android.com/jetpack/androidx/releases/room3)（`androidx.room3`） |
| KSP | 2.3.16 |
| FastAPI、uvicorn、pydantic | 0.170.1、0.58.0、2.14.4 |
| nlohmann/json、toml++、GoogleTest | 3.12.0、3.5.2、1.18.0 |

- **未確認**：Android Gradle PluginとGradleの組み合わせは、P1で決めます。Kotlin 2.5.0と合わない部品があれば、Kotlinを下げて全体をそろえます。
- **OpenCV、NumPy、Picamera2、libgpiod（2.2系）**：pipで入れず、Raspberry Pi OS（Debian 13系）のパッケージを使います。コンテナも同じDebianにし、実機と版をそろえます。
- **言語**：Pythonは3.13、C++は17、AndroidのtargetSdkは37、minSdkは28です。

## フォルダ構成

```text
iot-robot-base/
  protocol/
    schemas/         ws, http, ipc, action の JSON Schema
    constants.json   上限値と時間の唯一の定義
    vectors/         契約テストの入力例と期待値
  app/               com.io.iot.robot.base
    domain/          robot, drive, patrol, action, history, pairing
    data/            remote, local, platform
    presentation/    connect, pairing, drive, patrol, action, history,
                     settings, common
    androidApp/      起動、DI、権限
    iosShared/       iOSのDI、権限、QRコード、画面の向き（Kotlin）
    iosApp/          起動、画面の入れ物（Swift）、通しの試験
  robot/
    motiond/         include/robot_base/{core,hal,ipc}, src, tests
    common/          robot_base_common（ソケット、ログ、定数）
    behavior/        robot_base_behavior
                     （mode, patrol, vision, action, media, store）
    api/             robot_base_api（ws, http, auth, lease）
    deploy/          systemd, config.txt の例, robot.toml
  simulator/         robot_base_sim（world, sensors, camera, faults）
  hardware/          回路図、部品表、配線表、電気の計算
  docs/              設計書、open-questions.md、試験記録
```

## 名前の決まり

| 対象 | 名前 |
| --- | --- |
| リポジトリ | `iot-robot-base` |
| 作品とアプリの表示名 | ミマワリ（仮称） |
| Kotlin、Android `applicationId`、iOS Bundle ID | `com.io.iot.robot.base` |
| Kotlinのパッケージ | `com.io.iot.robot.base.<層>.<機能>` |
| Python | `robot_base_common`、`robot_base_behavior`、`robot_base_api`、`robot_base_sim` |
| C++の名前空間 | `robot_base::core`、`robot_base::hal`、`robot_base::ipc` |
| サービス、利用者、置き場所、mDNS、QRコード | `robot-base` |

## 共通の決まり

- **単位**：m、m/s、rad/s、ミリ秒を使い、名前の末尾に単位を付けます。角度は、画面と定義ファイルが度、計算の中がラジアンです。
- **座標**：前がx、左がy、反時計回りが正です。首の左右は左が正、上下は上が正です。
- **ID**：ULIDの文字列を使います。アクションの`id`だけは、標準の5種の名前（`nod`など）も使うため、1〜64文字の英数字、`-`、`_`とします。アプリが作る`id`はULIDです。
- **上限値**：`constants.json`から、Kotlin、Python、C++の定数をビルド時に生成します。同じ数字を3か所に手で書きません。
- **ログ**：1行1件のJSONで、時刻、プロセス名、重要度、出来事、`request_id`を持ちます。トークン、QRコードの値、写真の中身は書きません。
- **仕様にない判断**：`docs/open-questions.md`に記録し、実装を止めて確認します。安全に関わる値は、実装側で変えません。

## フェーズとの対応

| フェーズ | 実装する範囲 | 完了を示す試験 |
| --- | --- | --- |
| P1 | 通信仕様、定数の生成、3プロセスの骨組み、仮想の部屋、ビルドの確認 | 契約テスト |
| P2a | motiond全体、操縦権、ペアリングの受付 | F-01〜F-11（F-06とF-08は手順の確認）、E-01、E-02 |
| P2b | アプリの接続、ペアリング、操縦の画面 | アプリからの操縦と停止 |
| P3a | アクションの検証、保存、再生（本体） | 共通の入力例、`make sim-actions` |
| P3b | アクションの一覧、編集、確認の画面（アプリ） | 共通の入力例、E-03 |
| P4a | 自走の前の安全の処理、マーカー、巡回、帰還、記録と写真（本体） | F-12、E-04〜E-09、`make sim-patrol` |
| P4b | 巡回と履歴の画面（アプリ） | アプリからの巡回と、履歴の表示 |
| P4c | 映像の配信と表示（本体とアプリ） | E-10、`make sim-video` |
| P5a | iOSのアプリ | `make ios-e2e`、iOSシミュレーターでの操縦と停止 |
| P5b | 品質ゲートの残り、公開用の書類、v0.9.0 | 全試験 |
| P6a | 実機用の下位層、カメラ、設置、回路図、手順書（部品が届く前） | 偽の部品での単体試験、arm64のビルド。実機の試験は含まない |
| P6b | 組み立てと、部品ごとの確認（部品が届いた後） | H-01〜H-04 |
| P7 | 床での走行と調整 | H-05〜H-08 |
