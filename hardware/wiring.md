# 配線表

机の上で作った表です。**この表のとおりに組んで動くことは、まだ確かめていません。** 組み立ての手順は P6a の PR 2 で書きます。図は [circuit.svg](circuit.svg)、数値の根拠は [electrical.md](electrical.md) です。

⚠️ [OQ-40〜OQ-45](../docs/open-questions.md) が決まるまで、非常停止、電源検知、監視回路、サーボの電源の配線を始めないでください。

## 番号の照合

「定数」の列は、プログラムの [pins.hpp](../robot/motiond/include/robot_base/hal/rpi/pins.hpp) の名前です。番号と、40ピンの端子の位置が食い違うと、`make deps-check` と CI が不合格になります。

線の太さは、信号が 26〜24 AWG（流れるのは数 mA）、電源は下の表のとおりです。

## 1. 信号：Raspberry Pi から

電圧はすべて 3.3 V です。5 V の信号を Pi の端子につなぐと壊れます。

| 信号 | 定数 | GPIO | 端子 | 相手 | 相手のピン | 向き | 太さ |
| --- | --- | --- | --- | --- | --- | --- | --- |
| モーター PWM 左 | `kPwmLeft` | 12 | 32 | TB6612FNG | PWMA | 出力 | 26 AWG |
| モーター PWM 右 | `kPwmRight` | 13 | 33 | TB6612FNG | PWMB | 出力 | 26 AWG |
| 方向 左1 | `kAin1` | 5 | 29 | TB6612FNG | AIN1 | 出力 | 26 AWG |
| 方向 左2 | `kAin2` | 6 | 31 | TB6612FNG | AIN2 | 出力 | 26 AWG |
| 方向 右1 | `kBin1` | 16 | 36 | TB6612FNG | BIN1 | 出力 | 26 AWG |
| 方向 右2 | `kBin2` | 26 | 37 | TB6612FNG | BIN2 | 出力 | 26 AWG |
| エンコーダー 左A | `kEncoderLeftA` | 17 | 11 | 左モーター | 黄（A） | 入力 | 付属のケーブル |
| エンコーダー 左B | `kEncoderLeftB` | 27 | 13 | 左モーター | 白（B） | 入力 | 付属のケーブル |
| エンコーダー 右A | `kEncoderRightA` | 22 | 15 | 右モーター | 黄（A） | 入力 | 付属のケーブル |
| エンコーダー 右B | `kEncoderRightB` | 23 | 16 | 右モーター | 白（B） | 入力 | 付属のケーブル |
| 段差 前左 | `kCliffFrontLeft` | 24 | 18 | 段差の基板 | DO | 入力 | 26 AWG |
| 段差 前右 | `kCliffFrontRight` | 25 | 22 | 段差の基板 | DO | 入力 | 26 AWG |
| 段差 後左 | `kCliffRearLeft` | 9 | 21 | 段差の基板 | DO | 入力 | 26 AWG |
| 段差 後右 | `kCliffRearRight` | 8 | 24 | 段差の基板 | DO | 入力 | 26 AWG |
| 駆動電源の検知 | `kDrivePower` | 7 | 26 | 分圧の中点 | 18 kΩ と 10 kΩ の間（OQ-41） | 入力 | 26 AWG |
| 心拍 | `kHeartbeat` | 4 | 7 | CD74HC123E | 1B（2番） | 出力 | 26 AWG |

motiond が使わない信号です。PR 2 で使います。

| 信号 | GPIO | 端子 | 相手 | 相手のピン |
| --- | --- | --- | --- | --- |
| I2C SDA | 2 | 3 | I2C の全部品 | SDA |
| I2C SCL | 3 | 5 | I2C の全部品 | SCL |
| LED | 10 | 19 | 74AHCT125 | 1A（2番）。1Y（3番）から WS2812B の DIN へ。1OE（1番）は GND |
| 音 BCLK | 18 | 12 | MAX98357A | BCLK |
| 音 LRCLK | 19 | 35 | MAX98357A | LRC |
| 音 データ | 21 | 40 | MAX98357A | DIN |

- 段差は、床があれば Low、段差か断線なら High です。**手に入れた基板の向きが逆のものもあるので、つなぐ前にテスターで確かめます。**
- エンコーダーの電源（青）は 3.3 V につなぎます。A と B は基板の中で電源へ 10 kΩ で引き上げられるので、5 V につなぐと Pi に 5 V がかかります。

## 2. I2C

| 部品 | 定数 | アドレス | 電源 | アドレスの決め方 |
| --- | --- | --- | --- | --- |
| PCA9685 | `kPca9685` | 0x40 | VCC 3.3 V、V+ はサーボの 5 V | A0〜A5 を開放 |
| INA219 | `kIna219` | 0x41 | 3.3 V | A0 をはんだでつなぐ |
| SHT31 | `kSht31` | 0x44 | 3.3 V | **ADR を GND につなぐ**。開放だと 0x45 |
| ICM-42688-P | `kIcm42688` | 0x68 | VDD と VDDIO に 3.3 V | **AD0 を GND、CS を 3.3 V** につなぐ。開放にしない |
| VL53L1X（起動時） | `kRangeDefault` | 0x29 | 3.3 V | 3個とも同じ。起動のたびに変える |
| VL53L1X 前左 | `kRangeFrontLeft` | 0x30 | 3.3 V | motiond が変える |
| VL53L1X 前右 | `kRangeFrontRight` | 0x31 | 3.3 V | motiond が変える |
| VL53L1X 後 | `kRangeRear` | 0x32 | 3.3 V | motiond が変える |

## 3. PCA9685 の出力

| 信号 | 定数 | チャンネル | 相手 | 電圧 |
| --- | --- | --- | --- | --- |
| 首の左右 | `kPanChannel` | 0 | サーボ | 信号 3.3 V、電源 5 V |
| 首の上下 | `kTiltChannel` | 1 | サーボ | 信号 3.3 V、電源 5 V |
| 起動 前左 | `kXshutFrontLeft` | 4 | VL53L1X 前左の XSHUT | 3.3 V |
| 起動 前右 | `kXshutFrontRight` | 5 | VL53L1X 前右の XSHUT | 3.3 V |
| 起動 後 | `kXshutRear` | 6 | VL53L1X 後の XSHUT | 3.3 V |

XSHUT には、PWM（信号）の列だけをつなぎます。同じ並びの V+（5 V）にはつなぎません。

## 4. 監視回路（CD74HC123E）

使うのは片方の回路だけです。

| ピン | 名前 | つなぐ先 | 電圧 | 太さ |
| --- | --- | --- | --- | --- |
| 1 | 1A | GND | 0 V | 26 AWG |
| 2 | 1B | GPIO 4（心拍） | 3.3 V | 26 AWG |
| 3 | 1R | 3.3 V | 3.3 V | 26 AWG |
| 13 | 1Q | TB6612FNG の STBY と、10 kΩ で GND | 3.3 V | 26 AWG |
| 14 | 1Cx | 1 µF（15番との間） | - | 部品を直接 |
| 15 | 1RxCx | 330 kΩ で 3.3 V、1 µF（14番との間） | - | 部品を直接 |
| 9、10、11 | 2A、2B、2R | GND | 0 V | 26 AWG |
| 8 | GND | GND | 0 V | 26 AWG |
| 16 | VCC | 3.3 V。0.1 µF をピンの近くに置く | 3.3 V | 26 AWG |

⚠️ TB6612FNG の基板（AE-TB6612-BO）の **J1 は、絶対にはんだでつながないでください。** つなぐと STBY がいつも有効になり、監視回路が働きません。

## 5. 電源

太さは、電圧の下がりの計算だけで選びました。発熱での上限は、買う電線の仕様で確かめます（要確認）。

| 線 | 経路 | 電圧 | 太さ |
| --- | --- | --- | --- |
| 電池の＋ | 電池 → ヒューズ → 主電源のスイッチ → 分岐 | 6.4〜8.4 V | 18 AWG |
| Pi の系統 | 分岐 → D36V50F5 の VIN | 6.4〜8.4 V | 18 AWG |
| Pi の 5 V | D36V50F5 の VOUT → Pi の端子 2、4 | 5 V | 18 AWG |
| モーターの系統 | 分岐 → INA219（VIN+、VIN-）→ 非常停止の接点1 → TB6612FNG の VM | 6.4〜8.4 V | 20 AWG |
| サーボの系統 | 分岐 → 非常停止の接点2 → 5 V の降圧 → PCA9685 の V+ | 6.4〜8.4 V、5 V | 20 AWG |
| モーター | TB6612FNG の AO1、AO2（左）、BO1、BO2（右）→ 赤と黒 | 0〜8.4 V | 付属のケーブル |
| 3.3 V | Pi の端子 1、17 → センサー、74HC123、TB6612FNG の VCC | 3.3 V | 24 AWG |
| GND | 電池の−を1か所に集め、降圧、TB6612FNG の PGND、Pi の端子 6 へ別々に引く | 0 V | 18 AWG |

- ヒューズは、電池の＋から一番近い所に入れます。値は [electrical.md](electrical.md) のとおり、まだ決められません。
- 470 µF 以上のコンデンサーを、TB6612FNG の VM と PGND の間、サーボの V+ と GND の間に入れます。VM の側は OQ-41 の決定で変わります。
- サーボ用の降圧は、部品表の品が使えないため未定です（OQ-40）。
