# 5. データ・運用・テスト

2026年12月29日

データの決まりは、できるだけDBの制約で守ります。次の定義はSQLiteで実行し、出発点の重複や理由のない未到達が拒否されることを確認しました。

## テーブル定義

```sql
CREATE TABLE waypoints (
  id TEXT PRIMARY KEY,
  name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 20),
  marker_id INTEGER NOT NULL UNIQUE CHECK (marker_id BETWEEN 0 AND 49),
  is_home INTEGER NOT NULL DEFAULT 0 CHECK (is_home IN (0, 1)),
  position INTEGER NOT NULL CHECK (position BETWEEN 0 AND 8),
  temp_min REAL, temp_max REAL, humid_min REAL, humid_max REAL,
  warn_action_id TEXT NOT NULL DEFAULT 'warn' REFERENCES actions(id),
  CHECK ((is_home = 1) = (position = 0))
);
CREATE UNIQUE INDEX ux_waypoints_position ON waypoints(position);

CREATE TABLE patrol_runs (
  id TEXT PRIMARY KEY,
  started_at INTEGER NOT NULL,
  ended_at INTEGER,
  duration_ms INTEGER,
  result TEXT CHECK (result IN
    ('completed', 'return_failed', 'cancelled', 'safety_stop', 'power_loss')),
  early_return INTEGER NOT NULL DEFAULT 0 CHECK (early_return IN (0, 1)),
  clock_synced INTEGER NOT NULL CHECK (clock_synced IN (0, 1))
);
CREATE INDEX ix_runs_started ON patrol_runs(started_at DESC);

CREATE TABLE photos (
  id TEXT PRIMARY KEY,
  file_name TEXT NOT NULL UNIQUE,
  bytes INTEGER NOT NULL,
  taken_at INTEGER NOT NULL
);

CREATE TABLE visits (
  id TEXT PRIMARY KEY,
  run_id TEXT NOT NULL REFERENCES patrol_runs(id) ON DELETE CASCADE,
  seq INTEGER NOT NULL,
  waypoint_name TEXT NOT NULL,
  marker_id INTEGER NOT NULL,
  result TEXT NOT NULL CHECK (result IN ('reached', 'unreached')),
  reason TEXT CHECK (reason IN ('not_found', 'blocked', 'lost', 'low_battery')),
  temp_c REAL, humid_pct REAL,
  abnormal INTEGER NOT NULL DEFAULT 0 CHECK (abnormal IN (0, 1)),
  photo_id TEXT REFERENCES photos(id) ON DELETE SET NULL,
  visited_at INTEGER NOT NULL,
  UNIQUE (run_id, seq),
  CHECK ((result = 'unreached') = (reason IS NOT NULL))
);

CREATE TABLE actions (
  id TEXT PRIMARY KEY,
  name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 20),
  definition TEXT NOT NULL CHECK (json_valid(definition)),
  builtin INTEGER NOT NULL DEFAULT 0 CHECK (builtin IN (0, 1)),
  updated_at INTEGER NOT NULL,
  revision INTEGER NOT NULL DEFAULT 1 CHECK (revision >= 1)  -- 最後の番号は meta の actions_revision
);

-- clients だけは /var/lib/robot-base/clients.db に置く（robot-api 専用）
CREATE TABLE clients (
  id TEXT PRIMARY KEY,
  device_name TEXT NOT NULL,
  token_sha256 BLOB NOT NULL UNIQUE CHECK (length(token_sha256) = 32),
  created_at INTEGER NOT NULL
);

CREATE TABLE events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  at INTEGER NOT NULL,
  kind TEXT NOT NULL,
  code TEXT,
  detail TEXT
);
CREATE INDEX ix_events_at ON events(at);

CREATE TABLE meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
```

- 時刻はUTCのミリ秒です。
- `clients`だけは別のファイル`/var/lib/robot-base/clients.db`に置き、robot-apiだけが開きます。2つのプロセスが同じDBの版上げをせずに済み、トークンの照合値をほかのプロセスから離せます。
- 接続ごとに`foreign_keys=ON`、`journal_mode=WAL`、`synchronous=FULL`、`busy_timeout=3000`を設定します。
- ルートの更新は、1つのトランザクションで全部を入れ替えます。ルートの`revision`は`meta`表に置きます。
- 版上げは`migrations/0001_init.sql`からの連番で、起動時に`user_version`より新しいものを順に適用します。失敗したら元に戻し、起動を止めます。適用の前にDBの写しを1つ残します。
- 標準のアクション5種は、`robot.db`の版上げで入れます。版上げの処理は2つのDBで共通です（`robot_base_common.database`）。
- 写真は`/var/lib/robot-base/photos/`に、DBは`/var/lib/robot-base/robot.db`に置きます。
- 終わりを保存できなかった巡回は、次の巡回の開始か起動のときに`power_loss`として閉じます。
- 古い記録の削除は、起動時と1時間ごとに行い、巡回中は行いません。空きが足りなくても、最新の10回分は消しません。それでも10%に届かなければ、`patrol.low_space`をログに残して終えます。30日を過ぎた記録は、最新の10回分でも消します。30日を過ぎた`events`も消します。

## 設定ファイル

```toml
[robot]
id = "robot-base-01"

[wheels]
diameter_m = 0.070        # 実測して書き換える
track_m = 0.150           # 左右の車輪の間隔。実測して書き換える
edges_per_rev = 1204      # A相とB相の両エッジの合計

[limits]
forward_mps = 0.30        # 0.50まで。段差センサーの位置で決める
backward_mps = 0.15
angular_rps = 1.00        # 1.50まで
accel_mps2 = 0.5
decel_mps2 = 1.0
emergency_decel_mps2 = 2.0

[pi]
kff = 1.43
kp = 1.2
ki = 6.0

[servo]
pan_center_us = 1500
tilt_center_us = 1500
us_per_deg = 10.0

[mounting]                      # 取り付けた向き。実機で確かめて書き換える
motor_left_inverted = false
motor_right_inverted = true
encoder_left_inverted = false
encoder_right_inverted = true
pan_inverted = false
tilt_inverted = false
imu_front = "+x"
imu_left = "+y"
imu_up = "+z"

[camera]                        # 仮の値。実機で確かめて書き換える
exposure_max_us = 10000
lens_position = 0.67            # 1 ÷ 距離（m）
rotate_180 = false

[eyes]
brightness = 0.10               # 0.25まで

[sound]
device = "plughw:CARD=MAX98357A"
volume = 0.30
```

ファイルは`/etc/robot-base/robot.toml`です。ペアリング用の秘密の値は`/etc/robot-base/pairing.secret`に分け、rootだけが読める権限にします。systemdの`LoadCredential=`で、robot-apiにだけ渡します。初回の設置時に乱数で作り、`setup.sh qr`でQRコードを端末に表示します。`[camera]`、`[eyes]`、`[sound]`に誤りがあれば、その部品だけを使いません。

## 起動の設定

| サービス | 順番 | 主な設定 |
| --- | --- | --- |
| `robot-base-motiond` | 1 | `Type=notify`、`WatchdogSec=1`、`Restart=always`、`RestartSec=0.2`、`LimitRTPRIO=60` |
| `robot-base-behavior` | 2 | `Type=notify`、`WatchdogSec=10`、`Restart=always`、`RestartSec=1` |
| `robot-base-api` | 3 | 同上 |

- 3つとも`StartLimitIntervalSec=0`とし、何度失敗しても再起動を続けます。
- 依存は`Wants`でつなぎます。1つが落ちても、ほかを巻き込みません。
- 実行は専用の利用者`robot-base`で行います。GPIO、I2C、PWMの権限はmotiondだけに、カメラ、SPI、音の権限はbehaviorだけに与えます。
- リアルタイムの優先度は、motiondが自分のスレッドごとに付けます。`CPUSchedulingPolicy=fifo`はプロセス全体に効き、通信スレッドまで優先されるため使いません。
- motiondの起動の通知と監視の合図は、制御ループの1周が進んでいるときだけ送ります。心拍を止める故障の後も続けます。再起動で心拍が戻るのを避けるためです。
- behaviorとrobot-apiの合図は、受付と同じイベントループから送ります。
- OSの監視は`RuntimeWatchdogSec=10`です。
- `/run/robot-base/`はtmpfiles.dで作ります。`RuntimeDirectory=`は、サービスの停止時に中身を消し、緊急停止の印とほかのソケットを失うため使いません。

### 権限

| サービス | グループ | 開ける部品 |
| --- | --- | --- |
| motiond | `gpio`、`i2c` | `/dev/gpiochip0`、`/dev/i2c-1`、PWM（sysfs） |
| behavior | `video`、`spi`、`audio`、`robot-base-power` | カメラ、`/dev/spidev0.0`、ALSA |
| robot-api | なし | なし（`PrivateDevices=yes`） |

グループとDevicePolicyの両方で分けます。カメラの部品が使うデバイスは公式の資料だけでは確かめきれないので、実機で足りなければ直します（要実測）。

### 設置と更新

`robot/deploy/setup.sh`が入れます。手順は[手順書](../hardware-bringup.md#更新と前の版へ戻す)にあります。

- 中身から決めた名前のフォルダ（`/opt/robot-base/releases/<版>-<印>`）に作り、`current`の指す先を最後に変えます。途中で電源が切れても、作りかけの版は使いません。1つ前は`previous`に残します。
- 変えるものがなければ、何も書きません。`robot.toml`、`camera.json`、`pairing.secret`は、あれば触りません。
- 初めて入れたときは、サービスを動かしません。部品を確かめる前に、心拍を始めないためです。
- 前の版へ戻すとき、DBの版が新しければ断ります。前のプログラムは起動できないためです。

### config.txt

| 行 | 公式の資料で確かめたこと | 残る確認 |
| --- | --- | --- |
| `dtparam=i2c_arm=on,i2c_arm_baudrate=400000` | 2つの名前 [O] | - |
| `dtparam=audio=off` | 名前。アナログ音声は、PWMを2つとも使う [O] | 前にある`audio=on`より優先されるかは要実測 |
| `dtoverlay=pwm-2chan,pin=12,func=4,pin2=13,func2=4` | GPIO 12と13の組み合わせ [O] | - |
| `dtoverlay=spi0-0cs,no_miso` | GPIO 7、8、9を空ける [O] | - |
| `dtoverlay=max98357a,no-sdmode` | 指定しないとGPIO 4を使う [O] | - |
| `core_freq=500`、`core_freq_min=500` | 名前と、Pi 4の既定の最大が500 [C] | LEDの信号の時間が安定するかは要実測 |

[O] [オーバーレイのREADME](https://github.com/raspberrypi/firmware/blob/master/boot/overlays/README)、[C] [config.txtの説明](https://www.raspberrypi.com/documentation/computers/config_txt.html)

## シミュレーター

`docker compose up`で、本体の3プロセスと仮想の部屋を起動します。公開するのは、8080（本体のAPI）と、開発機からだけ見える8090（部屋の表示と故障の操作）です。

| 部品 | 内容 |
| --- | --- |
| `world` | 5 msごとに、車輪の速度から位置と向きを計算する。モーターは時定数0.15秒の遅れを持つ |
| `sensors` | 壁までの距離、段差、傾き、電圧、場所ごとの温湿度を計算し、決めた乱数でずれを加える |
| `camera` | 壁とマーカーを1280×960で描く。配信用は、はじめから640×480で描く。頼まれるたびに、その瞬間の1枚を返す。部屋の計算を遅らせないよう、別のプロセスで描く |
| `watchdog` | 心拍の立ち上がりが150 ms来なければ、駆動を切る |
| `scenarios/*.toml` | 部屋の形、マーカー、置く物、温湿度の違う場所、初期位置、故障を起こす時刻。`POST /scenario`で入れ替える |

乱数の種と時刻の進み方はシナリオに書き、同じ結果を再現できるようにします。

| 故障のコマンド | 起こること |
| --- | --- |
| `net.drop` | アプリとの通信を切る |
| `proc.stop <名前>`、`proc.kill <名前>` | プロセスを固まらせる、または落とす |
| `cliff.set <位置>`、`cliff.clear` | 段差センサーを反応させる、戻す |
| `tilt.set <角度>` | 本体を傾ける |
| `range.fault <位置>`、`range.clear` | 距離センサーの通信エラーを起こす、戻す |
| `wheel.jam <左右>`、`wheel.free` | 車輪を回らなくする、戻す |
| `battery.set <電圧>` | 電池の電圧を変える |
| `power.cut`、`power.restore` | 非常停止ボタンを押す、戻す |
| `marker.hide <番号>`、`marker.show` | マーカーを隠す、全部を戻す |
| `path.block <番号>`、`path.clear` | そのマーカーへの途中に物を置く、全部を片付ける |
| `camera.freeze`、`camera.thaw` | カメラが答えなくなる、戻る |

仮想のカメラは、首の左右の軸の真上、車体の中心にあるものとします。焦点距離は1200ピクセルで、3 m先の10 cmが40ピクセルに写ります。

仮想のカメラでの、マーカーの方位と距離の誤差です。画面の中の21か所で測りました（`make vision-accuracy`）。

| 距離 | 方位の最大 | 距離の最大（正面、30度、45度） | 距離の最大（斜め60度） |
| --- | --- | --- | --- |
| 0.5 m | 0.01度未満 | 0.1 cm | 0.1 cm |
| 1 m | 0.01度未満 | 0.3 cm | 0.2 cm |
| 2 m | 0.01度未満 | 1.1 cm | 1.4 cm |
| 3 m | 0.01度 | 3.1 cm | 6.4 cm |

部屋の計算が50 ms以上遅れたら、`world.late`として記録します。遅れは、motiondにはセンサーの故障に見えるためです。

ぶれ、レンズのゆがみ、暗さは描いていないので、実機の誤差の根拠にはしません。

## 故障の試験

P2では0.3 m/sで走行中に起こし、記録した時刻から測ります。F-06とF-08は、シミュレーターでは手順の確認だけです。

開発機や仮想マシンが止まると、motiondは周期の超過を`SENSOR_FAULT`として止めます。判定の値は変えません。失敗した試行も記録に残し、motiondのログで周期の超過（`part`が`timing`か、故障した周の`interval_us`が2周分を超える）が原因と確かめられた場合だけ、2回までやり直します。部屋の計算が100 ms以上遅れ、その間に故障が起きたと、`world.late`のログから確かめられた場合も同じです。やり直した回数と理由は、0回のときも結果に出します。

| ID | 要件 | 起こすこと | 合格の条件 |
| --- | --- | --- | --- |
| F-01 | S-01 | `net.drop` | 最後の指令から340 ms以内に減速を始め、800 ms以内に停止。20 cm以内 |
| F-02 | S-02 | 壁へ前進 | 25 cm以上離れて停止。後退はできる |
| F-03 | S-03 | `cliff.set`を前後で | 40 ms以内にブレーキ。確認後は反対方向へ、実際の速度で0.1 m/s以下だけ |
| F-04 | S-04 | 傾き35度 | 150 ms以内にブレーキ。10度以下に戻るまで確認できない |
| F-05 | S-05 | `proc.stop behavior` | 340 ms以内に減速を始める。1秒後の理由に`BEHAVIOR_LOST`がある |
| F-06 | S-06 | `proc.stop motiond` | 200 ms以内に駆動が切れる。復帰後は`RESTARTED`か故障で止まったまま |
| F-07 | S-07 | 緊急停止。behaviorを固めた状態でも行う | 受信から40 ms以内にブレーキ |
| F-08 | S-08 | `power.cut`、`power.restore` | 戻しただけでは動かず、解除操作の後に動ける |
| F-09 | S-09 | `range.fault`、`wheel.jam`、`battery.set 6.7` | それぞれ200 ms、600 ms、1.2秒以内に減速を始める。減速の開始から350 ms以内に停止 |
| F-10 | S-06、S-07、S-08 | `E_STOP`中に`proc.kill motiond`。`power.restore`の後でも行う | 再起動後も`E_STOP`。確認だけでは動けず、解除と確認の後に動ける。印を壊した場合も`E_STOP` |
| F-11 | S-05、S-06 | motiondの再起動後に`proc.kill behavior` | behaviorが戻っても`RESTARTED`が残り、操縦者の確認まで動けない |
| F-12 | S-07 | ACTIONとPATROLで`proc.stop api` | 540 ms以内に減速を始め、理由は`API_LOST`。`make sim-actions`と`make sim-patrol`で確かめる |

どの試験でも、停止後に人の確認なしで動き出したら不合格です。

プロセスを固まらせる試験は、停止の信号を送る直前の時刻から測ります。頼んだ時刻から測ると、信号が届くまでの遅れが、本体の遅れとして入ります。頼んだ時刻からの値と、信号を送る直前と直後の時刻も記録に残し、並べて出します。

## 全体の試験

| ID | 内容 | 合格の条件 |
| --- | --- | --- |
| E-01 | ペアリング、再起動、10分後の受付 | 10分以内だけ登録でき、5回失敗で閉じる |
| E-02 | 2台で接続 | 操縦は1台だけ。緊急停止は両方からできる |
| E-03 | アクションの作成、保存、再生 | Kotlin側とPython側の補間の差が0.001度以内 |
| E-04 | 4地点の巡回と帰還 | 全地点に到達し、出発点のマーカーから50 cm±5 cm、方位5度以内に停止。正面からの角度は値だけを報告 |
| E-05 | 1地点のマーカーを隠す | その地点だけ未到達。ほかを回って帰還 |
| E-06 | 出発点が直接は見えない部屋 | 逆順にたどって帰還 |
| E-07 | 出発点のマーカーを隠す、巡回中に6.9 V | 前者は「帰還できず」、後者は早めの帰還 |
| E-08 | 巡回中にアプリを切断 | 巡回は続き、再接続後に履歴がそろう |
| E-09 | 書き込み中に全プロセスを強制終了 | 確定済みの地点が残り、結果は「電源断」 |
| E-10 | 応答の遅い端末で映像を受信 | ほかの端末の操作の遅延が150 ms以下。緊急停止はF-07と同じ40 ms以内 |

## 実機の試験

| ID | 内容 | 合格の条件 |
| --- | --- | --- |
| H-01 | 監視回路だけの動作 | 心拍の停止から100〜200 msでSTBYがLow |
| H-02 | 起動、再起動、電源投入の瞬間 | モーターが動かない |
| H-03 | 非常停止ボタン | 駆動とサーボの電源が切れ、Piは動き続ける |
| H-04 | 車輪を浮かせたF-01〜F-11 | 上の表と同じ |
| H-05 | 停止距離の実測。各10回 | 最も悪い値が、基本設計の目標以内 |
| H-06 | 監視回路が働いたときの惰性の距離 | 実測して記録。25 cmを超えたら最高速度を下げる |
| H-07 | 操作と映像の遅延、制御周期、連続動作 | 非機能要件の目標以内 |
| H-08 | 4地点の巡回を10回 | 9回以上で全地点に到達し、出発点へ戻る |

H-01〜H-04に合格するまで、床では走らせません。

## 品質ゲート

| 対象 | 確認すること | コマンド | CIのジョブ |
| --- | --- | --- | --- |
| C++ | 警告なしのビルド、単体試験、AddressSanitizerとUBSan | `make test-cpp` | `cpp` |
| C++ | 実機用の下位層を、Debian 13のarm64でビルドして単体試験 | `make test-rpi`（Docker） | `rpi` |
| C++ | clang-format、clang-tidy | `make lint-cpp` | `cpp` |
| C++ | `core`の分岐の網羅率90%以上（安全判定は100%） | `make cov-cpp` | `cpp` |
| Python | ruff、mypyの厳格設定 | `make lint-python` | `python` |
| Python | pytest。`patrol`、`vision`、`action`、`video`の網羅率85%以上 | `make test-python` | `python` |
| Kotlin | ktlint | `make lint-kotlin` | `android` |
| Kotlin | 共通コードの試験、`:domain`の網羅率85%以上 | `make test-kotlin`、`make ios-test` | `android`、`ios` |
| Kotlin | AndroidとiOSのビルド。公開用に開発用の機能がないこと | `make android-app`、`make ios-app` | `android`、`ios-app` |
| 共通 | 契約テスト（3言語） | `make test` | `python`、`cpp`、`android` |
| 共通 | 故障の試験 | `make sim-faults`、`sim-actions`、`sim-patrol` | 同じ名前のジョブ |
| 共通 | 依存部品の脆弱性の確認 | `make vuln-check` | `vulnerabilities`（週1回も） |
| 共通 | 秘密の値の混入の確認 | `make secrets-check` | `secrets` |
| 共通 | 生成物の更新漏れ | `make gen-check` | `python` |
| 依存の向き | `:domain`がKtorやComposeを、`core`が`hal`の実装を参照していないこと | `make deps-check` | `python` |
| 版と文書 | 本体、motiond、Android、iOS、`CHANGELOG.md`の版が同じこと。文書の内部リンクが切れていないこと。配線表の番号がプログラムと同じこと | `make deps-check` | `python` |

### 依存部品の脆弱性

`tools/check_vulnerabilities.py`が、OSVのデータベース（osv.dev）で調べます。外へ送るのは、部品の名前と版だけです。直した版がある「重大」と「高」（CVSSで7.0以上）を不合格にします。

| 対象 | 調べる元 |
| --- | --- |
| Python | `requirements.lock`と`requirements-dev.lock` |
| Kotlin | Gradleが実際に選んだ版。間接の依存とビルドの道具も含む。Gradle本体も調べる |
| C++ | `FetchContent`の取得元のタグ |
| CI | GitHub Actionsの部品（コミットで固定し、版を横に書く）、gitleaks |
| シミュレーターのイメージ | 動かすイメージに入っているDebianのパッケージ。Debianが出している情報で、修正の有無を判断する |

調べられないもの、または調べても十分とは言えないものです。0件でも、安全とはみなしません。

| 対象 | 理由 |
| --- | --- |
| toml++、GoogleTest | OSVに、過去のものも含めて記録が1件もない。報告がないのか、集められていないのかを区別できない |
| gitleaksの中の部品 | 配布物の中の部品の一覧を取っていない。通信を切って動かし、影響を抑える |
| イメージを作る途中だけで使うコンパイラなど | 動かすイメージに残らないので、調べていない |
| CIの仮想マシン、Xcode、Android SDK、Kotlin/Nativeのコンパイラ | 部品の一覧がない。提供元の更新に従う |
| 評価が決まっていない脆弱性 | 「不明」として一覧に出す。不合格にはしない |

GitHub Actionsの部品は、OSVが版を比べられず、版を付けて聞くと必ず0件になります。名前で全部を受け取り、版の範囲は手元で比べます。

アクションの結合試験は`make sim-actions`です。behaviorの固まり（P3a-08）は、ばらつきを見るため、CIで別に20回続けて行います。走行中の停止はF-03、F-05、F-07と同じ時間で判定し、操縦する端末の異常な切断は500 ms以内に減速を始めることを確かめます。

CIは変更ごとに単体、契約、短い結合試験を動かします。巡回の結合試験（`make sim-patrol`）も変更ごとに動かし、E-04の5回と、そのほかの2つに分けて並べます。

iOSの画面からの通しの試験は`make ios-e2e`で、手元だけで動かします。不合格のときは、部屋と本体の記録を`app/iosApp/build/ios-e2e-simulator.log`に残します。試験の間の`SENSOR_FAULT`が、どれも開発機の遅れと記録で確かめられたときだけ、その試験を2回までやり直します。記録に秘密の値が見つかったら、残さずに不合格にします。

映像の結合試験は`make sim-video`です。E-10のほか、3分間の受信、5台へ配りながらの巡回、カメラの停止、操作用の接続だけの沈黙、10分間のメモリーを確かめます。E-10の操作の遅延は、指令が中継を通ってから車輪が動き出すまでに、アプリが送るまでの最長の待ち（`drive.min_interval_ms`）を足した値で判定します。CIでは3つに分けて並べます。

巡回の結合試験は、E-04〜E-09、巡回中のF-03、F-05、F-07、F-12を確かめます。部屋は`scenarios/patrol.toml`と、出発点が直接は見えない`scenarios/patrol_detour.toml`、旋回しないと近づけない`scenarios/patrol_cliff.toml`です。最後の部屋では、段差を確認した後に巡回を始め、動かずに終わることを確かめます。
