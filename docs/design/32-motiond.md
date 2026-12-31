# 2. motiond

2026年12月29日

motiondは、判定と制御を担う`core`を、時計にもGPIOにも触れない純粋なC++で作ります。実機、シミュレーター、単体試験の違いは`hal`の実装だけです。

## クラス

| クラス | 層 | 役割 |
| --- | --- | --- |
| `SafetySupervisor` | core | 停止理由の記憶、方向ごとの許可 |
| `VelocityShaper` | core | 障害物による上限、加減速の制限 |
| `DiffDrive` | core | 車体と車輪の速度の変換 |
| `WheelController` | core | 1輪分の速度制御。左右で2つ |
| `TiltEstimator` | core | 加速度と角速度から傾きを計算 |
| `StallDetector` | core | 出力しても回らない車輪を検出 |
| `ControlLoop` | core | 20 msごとの処理の順番 |
| `Hal`（インターフェース） | hal | モーター、エンコーダー、段差、電源検知、心拍 |
| `SlowBus`（インターフェース） | hal | I2Cの読み書き。別スレッドで動く |
| `RpiHal`、`SimHal` | hal | 実機用と、シミュレーター用 |
| `MotionServer`、`SafetyServer` | ipc | 2本のソケット |

## スレッド

| スレッド | 優先度 | 処理 | 受け渡し |
| --- | --- | --- | --- |
| 制御 | リアルタイム50 | 20 msごとの1周 | ほかを待たない |
| I2C | リアルタイム40 | 計測とサーボ | 最新値と時刻を、短いロックで交換 |
| 通信 | 通常 | 2本のソケット | 指令は最新の1件、停止要求は原子的なフラグ |

制御スレッドは、起動後にメモリ確保、ファイル操作、ログの書き込みをしません。ログは固定長の待ち行列に入れ、通信スレッドが書きます。

## 安全判定

```cpp
using Clock = std::chrono::steady_clock;

enum class Safety { Ok, SafeStop, EStop };

enum Reason : std::uint32_t {
  CommLost      = 1u << 0,
  Cliff         = 1u << 1,
  Tilt          = 1u << 2,
  BehaviorLost  = 1u << 3,
  LowBattery    = 1u << 4,
  SensorFault   = 1u << 5,
  Restarted     = 1u << 6,
  AppEstop      = 1u << 7,
  DrivePowerOff = 1u << 8,
  ApiLost       = 1u << 9,
};

struct Allow { bool forward{false}, backward{false}, rotate{false}; double limit_mps{0.0}; };

struct SafetyInputs {
  Clock::time_point now;
  bool manual{false}, moving_mode{false};
  std::optional<Clock::time_point> drive_expires_at, behavior_beat_at;
  std::optional<double> range_front_left_m, range_front_right_m, range_rear_m;
  bool cliff_fl{true}, cliff_fr{true}, cliff_rl{true}, cliff_rr{true};
  double tilt_deg{0}, battery_v{0};
  bool drive_power{false}, sensors_ok{false};
  bool autonomous{false}, api_connected{false};  // ACTION か PATROL、safety.sock の接続
  std::optional<Clock::time_point> api_beat_at;
};

struct SafetyOutput { Safety state; std::uint32_t reasons; Allow allow; };

class SafetySupervisor {
 public:
  explicit SafetySupervisor(std::uint32_t restored);  // 印から戻した E_STOP の理由。なければ0
  SafetyOutput evaluate(const SafetyInputs& in);  // 20 msごとに1回
  void request_estop();                           // safety.sock から
  bool acknowledge(std::uint32_t reasons);        // SAFE_STOP の確認
  bool release();                                 // E_STOP の解除
 private:
  std::uint32_t latched_;  // Restarted | restored で始める
};
```

初期値はすべて「危険」側です。配線や初期化を忘れても、動く側には倒れません。

### 理由が付く条件と消える条件

| 理由 | 付く条件 | 確認で消せる条件 |
| --- | --- | --- |
| `CommLost` | MANUALで、最初の指令を受けた後に期限が切れた。または開始から1秒、指令が来ない | robot-apiとの接続が戻っている |
| `Cliff` | 段差センサーが1回でも段差を示した | いつでも可。ただし段差がある方向の許可は出さない |
| `Tilt` | 30度を超えた状態が100 ms続いた | 10度以下が1秒続いている |
| `BehaviorLost` | 動作中に、心拍が300 ms来ない | 心拍が1秒続いている |
| `LowBattery` | 1秒平均が6.8 V未満 | 消せない。電池を交換して再起動 |
| `SensorFault` | 計測値が古い、または車輪が回らない | 正常な状態が1秒続いている |
| `Restarted` | motiondの起動時 | 自己診断に合格している |
| `AppEstop` | 緊急停止を受けた | 解除操作 |
| `DrivePowerOff` | 駆動電源の検知が2周続けてLow | Highが500 ms続いた後の解除操作 |
| `ApiLost` | ACTIONかPATROLの間に、robot-apiの心拍が500 ms来ない。または`safety.sock`の接続が切れた | 心拍が1秒続いている |

`ApiLost`は、アプリからの緊急停止が届かないまま動き続けないためのものです。

- 接続が切れたときは、500 msを待ちません。待つ間にbehaviorが再生を中断して`IDLE`になり、止まった理由が残らなくなるためです。
- `MANUAL`は、指令の途絶えを`CommLost`で見ます。`IDLE`では付けません。robot-apiの起動が遅いだけで、確認が必要な状態にしないためです。

### 確認と解除

- `ack`は、指定された理由のうち、条件を満たすものだけを消します。1つでも残れば`REASON_REMAINS`を返します。E_STOPの理由は`ack`では消えません。
- `release`は、E_STOPでなければ`INVALID_STATE`、解除の条件を満たさなければ`REASON_REMAINS`を返します。

### 緊急停止の記憶

`E_STOP`は、motiondが異常終了しても解除まで続けます。通信スレッドが`/run/robot-base/estop.json`に印を残し、起動時に読みます。

| 場面 | 決まり |
| --- | --- |
| 緊急停止を受けた | 先に出力を止め、次に印を書き、その後で応答する。書けなくても`E_STOP`を保ち、エラーを記録する |
| 駆動電源が切れた | 制御スレッドが止め、通信スレッドが次の処理で印を書く |
| 解除 | 解除の条件を確かめ、印を消してから理由を消す。印を消せなければ解除を断り、`E_STOP`を保つ |
| 解除の途中で次の緊急停止が来た | 解除を取りやめ、印を書き直して`E_STOP`を保つ |
| 起動時に印がない | `RESTARTED`だけで始める |
| 起動時に印がある | 印の理由と`RESTARTED`で始める |
| 起動時に印が読めない、壊れている | `APP_ESTOP`と`RESTARTED`で始める |

- 印の中身は、`APP_ESTOP`と`DRIVE_POWER_OFF`のうち付いている理由です。一時ファイルに書いてから名前を変え、書きかけの印を残しません。
- 解除した後も`RESTARTED`などが残っていれば`SAFE_STOP`になり、続けて操縦者の確認が必要です。
- OSが再起動すると印は消えます。その場合も`RESTARTED`で止まり、人の確認なしには動きません。

### 方向の許可

| 状況 | 前進 | 後退 | 旋回 | 速度の上限 |
| --- | --- | --- | --- | --- |
| 通常 | 可 | 可 | 可 | 設定値 |
| 前方の障害物で止めた後、左右とも32 cm以上に戻るまで | 不可 | 可 | 可 | 設定値 |
| 後方の障害物で止めた後、32 cm以上に戻るまで | 可 | 不可 | 可 | 設定値 |
| 前の段差を検出中（確認後） | 不可 | 可 | 不可 | 指令 0.08 m/s |
| 後ろの段差を検出中（確認後） | 可 | 不可 | 不可 | 指令 0.08 m/s |
| 前後とも段差を検出中 | 不可 | 不可 | 不可 | 0 |
| SAFE\_STOP、E\_STOP | 不可 | 不可 | 不可 | 0 |

**障害物での止め方と解き方**

| 向き | 止める条件 | 解く条件 |
| --- | --- | --- |
| 前進 | 左右の近い方の距離から決めた上限が0.02 m/s未満（約26 cm） | 左右の両方が32 cm以上（`obstacle_resume_m`） |
| 後退 | 25 cm以下 | 32 cm以上 |

- 起動した直後は、どちらも止めた状態から始めます。距離が分からないときも止めます。
- 止める距離と解く距離を同じにすると、距離センサーのずれで境目をまたぐたびに、少しずつ壁へ進みます。
- `allow`に入れるので、アプリにもアクションにも「進めない」と見えます。

段差から離れるときの上限0.1 m/s（`cliff_recovery_max_mps`）は、実際の速度の上限です。走り始めの行き過ぎを見込んで、指令の上限（`cliff_recovery_command_max_mps`）は0.08 m/sにします。

前後とも段差の場合は、持ち上げられた可能性もあります。人が平らな床に置き直すまで動きません。

## 1周の処理

```text
入力を読む（エンコーダー、段差、電源検知、I2Cの最新値、指令、停止要求）
傾きと車輪速度を更新
out = safety.evaluate(inputs)
if out.state == EStop または 理由に Cliff, DrivePowerOff がある:
    左右を短絡ブレーキ、速度の目標と積分を0に戻す
else:
    target = 期限内の指令。なければ (0, 0)
    許可のない向きの成分を0にする
    障害物と段差による上限をかける
    加減速の制限をかける（SAFE_STOP では2.0 m/s²、通常は1.0 m/s²）
    車輪速度へ変換し、PI制御でPWMを出す
出力の書き込みに成功したら、心拍を反転する
```

処理が20 msを超えたら回数を記録します。5周続けて超えた場合は`SensorFault`として止めます。

## 走行制御

**車輪への変換**：左右の間隔を`track_m`として、左は`v − ω × track_m ÷ 2`、右は`v + ω × track_m ÷ 2`です。どちらかが0.5 m/sを超えたら、曲がる半径を変えないように両方を同じ比率で下げます。

**障害物による上限**：近い方の距離を`d`（m）として、`0.5 × (d − 0.25) ÷ 0.35`を0〜0.5に収めた値です。前進だけにかけます。後退の上限は0.15 m/sなので、上限はかけず、上の表の条件で止めるだけにします。

**速度制御**：出力は`kff × 目標 + kp × 誤差 + 積分`で、−1〜1に収めます。

| 項目 | 初期値 |
| --- | --- |
| `kff` | 1.43（1 ÷ 最高速度0.70 m/s） |
| `kp`、`ki` | 1.2、6.0 |
| 車輪速度の平均 | 直近3周 |
| 積分の停止 | 出力が−1か1に達している間 |
| 停止の判定 | 目標が0で、速度が0.02 m/s未満なら出力0、積分も0 |

**調整の手順**（車輪を浮かせて行う）

1. 出力100%の速度を左右で測り、小さい方の逆数を`kff`にする。
2. `ki`を0にし、`kp`を0.5から上げる。0.3 m/sで振動し始める値の半分にする。
3. `ki`を2から上げ、1秒以内に誤差が5%に収まる最小の値にする。
4. 床に置き、行き過ぎが15%以内か確認する。

**車輪が回らない判定**：出力が30%を超え、速度が0.02 m/s未満の状態が500 ms続いたら`SensorFault`です。

## 計測

| 対象 | 周期 | 古いとみなす時間 | 備考 |
| --- | --- | --- | --- |
| 6軸IMU | 20 ms | 100 ms | 角速度98%、加速度2%の比率で傾きを計算 |
| 距離3個 | 33 ms | 150 ms | 測定範囲外は「障害物なし」。通信エラーは「故障」 |
| INA219 | 100 ms | 1秒 | 電圧は1秒平均 |
| SHT31 | 1秒 | 5秒 | 古くても走行は止めず、巡回の計測だけを無効にする |
| 段差、電源検知 | 20 ms | - | GPIOを直接読む |
| サーボの出力 | 変化時、最短20 ms | - | 首は毎秒120度まで |

距離センサーの「範囲外」と「故障」は別の値で返します。取り違えると、故障を障害物なしと誤解します。

## 起動時の自己診断

1. PWMを0、方向の出力をLowにし、心拍は出さない。
2. `robot.toml`を読み、`constants.json`の範囲に収まっているか確認する。
3. PCA9685の空きチャンネルで距離センサーを1個ずつ起こし、アドレスを変える。
4. I2Cの全部品を読み、値が妥当か確認する。
5. 首の信号を止める。首は動かさない。
6. 静止した状態で、1秒間の角速度の平均をずれとして記憶する。動いていたらやり直す。
7. 合格したら心拍を始める。不合格なら心拍を出さず、`SensorFault`と部品名を通知する。

## 首の動かし方

サーボは今の角度を教えないので、信号を出すまでの角度は「不明」です（OQ-11）。

| 状態 | 信号 | 角度 | 次へ進む条件 |
| --- | --- | --- | --- |
| 不明 | 出さない | `null` | 安全状態が`OK`の間に、首への指令が届く |
| 落ち着くのを待つ | 中央 | `null` | 0.5秒（`head.settle_ms`、仮の値） |
| 分かる | 毎秒120度までで目標へ | 書いた角度 | - |

- `OK`でない間に届いた指令は捨てます。確認した後に、前の指令で動き出しません。
- `SAFE_STOP`と`APP_ESTOP`では、信号を保って、その角度で止めます。
- 駆動電源が切れたら、信号を止めて「不明」に戻します。切れている間に、手で動かされることがあるためです。
- 書き込みが5回続けて失敗したら、部品が外れたとみなし、「不明」に戻して指令を捨てます。
- 中央から離れて止まっていれば、最初の信号で急に動きます。避ける方法がないので、手を離しておく必要があります。

## 終了時の処理

停止の信号を受けたら、短絡ブレーキ、速度0の確認（最長1秒）、PWMを0、心拍の停止の順に終えます。異常終了してこの処理ができない場合は、監視回路が止めます。
