# 4. アプリ

2026年12月29日

アプリは、本体から届いた状態を表示し、操作を要求として送るだけです。「止まっているはず」のような推測を画面に出しません。

## domainの型

```kotlin
enum class Mode { BOOT, IDLE, MANUAL, PATROL, ACTION, UNKNOWN }
enum class SafetyState { OK, SAFE_STOP, E_STOP, UNKNOWN }
enum class Controller { SELF, OTHER, NONE }

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data class Connected(val roundTripMs: Int?) : ConnectionState
    data class Reconnecting(val attempt: Int) : ConnectionState
    data class Failed(val cause: ConnectionError) : ConnectionState
}

data class RobotStatus(
    val mode: Mode,
    val safety: SafetyState,
    val reasons: Set<StopReason>,
    val allow: Allow,
    val batteryLevel: BatteryLevel,
    val batteryVolts: Double?,                // 分からなければ null。「—」と表示する
    val headPanDeg: Double?,                  // 首の操作を、今の角度から始めるため
    val headTiltDeg: Double?,
    val controller: Controller,
    val patrol: PatrolProgress?,
    val maxLinearMps: Double,
)

interface RobotGateway {
    val connection: StateFlow<ConnectionState>
    val status: StateFlow<RobotStatus?>
    val events: Flow<RobotEvent>
    val video: Flow<VideoFrame>
    suspend fun connect(robot: PairedRobot)
    suspend fun disconnect()
    fun drive(command: DriveCommand)          // 待たない。最新の1件だけ送る
    fun head(command: HeadCommand)
    suspend fun request(request: RobotRequest): Result<Unit>
}
```

知らない`mode`、`safety`、理由が届いたら`UNKNOWN`として扱い、操縦を始めさせません。

## 接続

| 状態 | 動き |
| --- | --- |
| 接続中 | 操作用の接続を先に張る。成功したら映像の接続を張る |
| 接続済み | 1秒ごとに`ping`。直近5回の中央値を遅延として表示 |
| 再接続中 | 0.5、1、2、4、5秒の間隔で試みる。以後は5秒ごと |
| 失敗 | 認証エラーと版の違いでは再接続しない。理由と次の操作を出す |

- 映像だけが切れた場合は、映像だけを張り直します。
- 再接続したら、状態を受け取るまで前の値を灰色で表示し、操作を無効にします。
- 再接続後に操縦を自動で再開しません。操縦者がもう一度「操縦を始める」を押します。

## 操縦権を取る順番

| 操作 | 送る順番 |
| --- | --- |
| 「操縦を始める」 | `control.acquire` → `mode.start` |
| 「確認しました」 | `control.acquire` → `safety.ack` |
| 「解除する」 | `control.acquire` → `safety.release` |
| アクションの「再生」 | `control.acquire` → `mode.start` |
| 緊急停止 | `safety.estop`だけ。操縦権を取らずに、すぐ送る |

- `status`の`controller`が`self`なら、`control.acquire`は送りません。
- `control.acquire`の成功の応答を待ってから、本来の要求を送ります。
- `CONTROL_BUSY`なら「ほかの端末が操縦中です」と表示し、本来の要求は送りません。
- 自動では取りません。接続したとき、つなぎ直したとき、状態が変わったときには送らず、必ず人の操作をきっかけにします。
- 背面に回るか、タブや画面を離れたら、`mode.stop`（操縦か再生をしていたときだけ）→ `control.release`の順に送ります。「確認しました」「解除する」だけを行った後も返します。画面の回転では返しません。
- 返す要求が済むまで、次の`control.acquire`は送りません。新しく取った操縦権まで返さないためです。

## 操縦の送信

```kotlin
class DriveSessionUseCase(private val gateway: RobotGateway) {
    suspend operator fun invoke(stick: StateFlow<StickInput>, maxLinearMps: Double) {
        try {
            while (true) {
                val sent = stick.value
                gateway.drive(sent.toCommand(maxLinearMps))
                delay(MIN_INTERVAL_MS)                       // 50
                withTimeoutOrNull(PERIOD_MS - MIN_INTERVAL_MS) {  // 100 - 50
                    stick.first { it != sent }               // 変わったらすぐ次を送る
                }
            }
        } finally {
            gateway.drive(DriveCommand.ZERO)
        }
    }
}
```

**スティックの変換**：中央から10%までは0です。それより外は0〜1に伸ばした値を`s`とし、`0.5 × s + 0.5 × s³`をかけて、低速を細かく操作できるようにします。半分倒すと約27%、いっぱいに倒すと100%です。

**緊急停止**：押した瞬間に送り、応答がなければ200 msごとに同じ`request_id`で送り直します。1秒たっても応答がなければ、物理ボタンを押すよう案内し、送信は続けます。

## 画面ごとの状態

| 画面 | 状態として持つもの | 空、失敗のときの表示 |
| --- | --- | --- |
| 接続 | 見つかった機体、登録済みの機体、入力中のIPアドレス | 「ロボットが見つかりません。同じWi-Fiにつながっているか確認してください」 |
| ペアリング | 読み取り中、送信中、結果 | 「受付時間を過ぎました。ロボットの電源を入れ直してください」 |
| 操縦 | 接続、状態、映像の新しさ、スティック、操縦権 | 「映像が止まっています」 |
| 巡回 | ルート、変更の有無、進み具合、開始できない理由 | 「出発点と地点を登録すると、巡回を始められます」 |
| アクション | 一覧、編集中の定義、検証結果、再生位置 | 「首の動きが速すぎます（毎秒120度まで）」 |
| 履歴 | 巡回の一覧、取り込み中の件数 | 「まだ巡回の記録がありません」 |
| 設定 | 速度の上限、保存容量、版 | - |

接続後の画面は、上のタブで切り替えます。P3bでは「操縦」と「アクション」の2つで、まだない画面のタブは出しません。

Androidでは、背面に回ったことを`onPause`で受けて、操縦と再生を終えます。`onStop`は、次の画面が落ち着くまで数秒遅れることがあるためです。

各画面は`UiState`を1つ持ち、操作は`Intent`で受けます。1回だけ出す案内は、状態の中に「未表示の案内」として持ち、表示したら消します。

### 緊急停止ボタン

- 画面の右上に、直径64 dp以上の赤い丸で常に表示します。文字は「停止」です。
- 接続中は必ず押せます。操縦権がなくても、ほかの処理の途中でも無効にしません。
- 指を離したときではなく、触れた時点で送ります。押した後に指がずれても、送信は取り消しません。
- 送信の状況（「届いていません」など）は、停止理由の案内に重ねず、場所を取って表示します。
- E\_STOP中は、同じ位置を「解除」に変えません。押し間違いを防ぐため、解除は中央の案内から行います。
- 届いていない間に「切断」「戻る」「登録を解除する」を押したら、すぐには切りません。画面の中で「緊急停止が届いていません。切断すると送れなくなります」と確かめ、選ぶまで送り続けます。確かめる間に届いたら案内を消し、切断はしません。
- 人に確かめる案内は、別の窓（ダイアログ）で出しません。緊急停止ボタンを覆うためです。

## 停止理由の文言

| 理由 | 見出し | 案内 | ボタン |
| --- | --- | --- | --- |
| `COMM_LOST` | 通信が途切れたため止まりました | 周りを確認してから再開してください | 確認しました |
| `CLIFF` | 段差を見つけて止まりました | 確認後、段差と反対の方向へゆっくり動かせます | 確認しました |
| `CLIFF`（前後とも） | 床を検出できません | 平らな床に置き直してください | 確認しました |
| `TILT` | 傾きを検出して止まりました | 平らな場所に置いてください | 確認しました |
| `BEHAVIOR_LOST` | 本体の処理が止まりました | 自動で復旧しています。戻らなければ電源を入れ直してください | 確認しました |
| `LOW_BATTERY` | 電池が少ないため止まりました | 電池を交換して、電源を入れ直してください | なし |
| `SENSOR_FAULT` | センサーか車輪に異常があります | 車輪に物が絡んでいないか確認してください | 確認しました |
| `RESTARTED` | 本体の走行制御が起動しました | 周りを確認してから操作を始めてください | 確認しました |
| `APP_ESTOP` | 緊急停止しました | 安全を確認してから解除してください | 解除する |
| `DRIVE_POWER_OFF` | 非常停止ボタンが押されています | 安全を確認し、ボタンを戻してから解除してください | 解除する |
| `API_LOST` | 本体の受付が止まったため、動きを止めました | その間は緊急停止が届きません。周りを確認してから再開してください。繰り返すときは、電源を入れ直してください | 確認しました |

理由が複数あるときは、E\_STOPの理由を先に出し、残りを下に並べます。確認が断られたら、「まだ原因が残っています」と出します。

## 巡回の画面

- 一番上に「出発点」を固定で置き、その下に最大8地点を並べます。長押しで並べ替えます。
- マーカー番号が重なったら、保存の前に該当の2行を示します。
- 巡回中は「2/4 キッチンへ移動中」のように表示し、帰りは「出発点へ戻っています」に変えます。
- 終了時の表示は、結果ごとに分けます。

| 結果 | 表示 |
| --- | --- |
| `completed` | 巡回を終えて、出発点に戻りました |
| `return_failed` | 巡回は終わりましたが、出発点に戻れませんでした。最後の場所から動いていません |
| `cancelled` | 巡回を中止しました |
| `safety_stop` | 途中で止まりました（理由を併記） |
| `power_loss` | 途中で電源が切れました |

早めに戻った場合は「電池が少ないため、早めに戻りました」を加えます。未到達の地点は、「マーカーが見つかりません」「途中がふさがれていました」などの理由も出します。

## アクションの一覧と再生

- 標準と自作を分けて並べ、走行を含むものには「車体が動きます」と出します。標準の5種は、決まった`id`（`nod`、`shake`、`joy`、`warn`、`sleep`）で見分け、複製だけを出します。
- 「再生」は、`IDLE`で安全状態が`OK`のときだけ押せます。
- 再生が終わったかは`status`の`mode`で決めます。終わり方は`action.finished`で知り、1秒待っても届かなければ「最後まで動いたかは確認できませんでした」と出します。
- 「止める」は`mode.stop`で、操縦権は持ったままにします。ほかの端末の再生には「止める」を出さず、緊急停止だけを使えます。
- 自作の追加は複製だけから始めます。新しい`id`はULIDで、本体に保存するまでは端末の下書きだけに置きます。

## アクションの編集

- 縦に5本の帯、横に時間を置きます。点は50 ms刻みに吸い付き、長押しで追加、ドラッグで移動します。
- 変更のたびに検証し、不合格の点を赤い枠と文で示します。色だけでは示しません。
- 確認の再生は、真上と横から見た簡単な図で行います。計算は`:domain`の補間を使います。
- 元に戻す操作は50回まで覚えます。保存前に閉じようとしたら、「編集を続ける」「下書きに残して閉じる」「変更を捨てる」から選んでもらいます。
- 変更のたびに、不合格のものも含めて下書きに残します。アプリが終わっても、一覧から続きを編集できます。
- 下書きには、編集の元にした定義と`revision`も残します。下書きの後に本体のものが変わっていたら、元の`revision`のまま保存し、本体に断らせます。
- 版が古くて断られたら、下書きを残したまま「ほかの端末で変更されています」と出し、「読み直す」「複製として保存」から選んでもらいます。読み直した後も「元に戻す」で、この端末の変更に戻せます。削除されていたら、新しいものとして保存できるようにします。
- 点は、選んで時刻と値を数字で変えることもできます。長押しの代わりに「点を足す」ボタンも置きます。

## 端末に保存するもの

| 保存先 | 中身 |
| --- | --- |
| Room | `cached_runs`、`cached_visits`、`cached_photos`（パスと容量）、`action_drafts` |
| 秘密の保存（Android Keystore、iOS Keychain） | トークン |
| 設定 | 登録した機体、速度の上限 |

`action_drafts`は、`robot_id`と`action_id`を主キーとし、`definition`（編集中の定義。通信と同じJSON）、`base`（編集を始めたときに本体にあった定義。新しいものではnull）、`updated_at`（ミリ秒）を持ちます。ほかの表はP4で作ります。

保存したファイルが壊れていたら、空の状態から始めて、接続画面で登録し直しを案内します。書き込みに失敗してもアプリは終わらせず、保存できなかったことを出します。

写真は200 MBまで保存し、超えたら古い順に消します。本体で履歴を一括削除したら、端末の写しも消します。機体の登録を解除したら、トークン、写し、アクションの下書きを消します。

## 権限とOSの設定

| OS | 必要なもの |
| --- | --- |
| Android | `INTERNET`、`CAMERA`（QRコードの読み取り時だけ）、[`ACCESS_LOCAL_NETWORK`](https://developer.android.com/privacy-and-security/local-network-permission)（targetSdk 37以上では実行時の許可が必要）、平文HTTPを許す設定 |
| iOS | `NSLocalNetworkUsageDescription`、`NSBonjourServices`に`_robot-base._tcp`、`NSCameraUsageDescription`、ATSの`NSAllowsLocalNetworking` |

- ローカルネットワークの許可は、接続画面で理由を説明してから求めます。拒否されたら、設定画面を開くボタンを出します。
- Androidの平文HTTPは、IPアドレスの範囲では制限できません。アプリ側で、接続先を家庭内のアドレス（10.0.0.0/8、172.16.0.0/12、192.168.0.0/16、169.254.0.0/16）に限ります。ホスト名は、解決した後のアドレスで確認します。
- 例外として、開発用ビルドだけ`localhost`と`10.0.2.2`を許します。
- 操縦画面と巡回の進み具合の画面、アクションの再生中は、画面を消灯させません。

## 使いやすさ

- 操縦は横向き、ほかの画面は縦向きを基本にします。操縦の開始は、指を離した状態でだけ受け付けます。
- 文字の拡大200%でも、停止ボタンと停止理由が隠れないようにします。
- 読み上げでは、状態の変化を「安全停止。段差を見つけて止まりました」のように通知します。
- 緊急停止と安全停止では、端末を振動させます。
