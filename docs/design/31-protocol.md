# 1. 通信仕様

2026年12月29日

通信はポート8080に集め、仕様の版は整数の`v`で表します。初版は`1`です。知らない項目は無視し、知らない`type`にはエラーを返します。`request_id`がない場合は、`request_id`を`null`にした`ack`で返します。

## WebSocketの共通事項

| 項目 | 決まり |
| --- | --- |
| 認証 | 接続時に`Authorization: Bearer <token>`。不正なら4401で閉じる |
| 版の違い | 接続時に`X-Protocol-Version: 1`。非対応なら4409で閉じる |
| 生存確認 | アプリが1秒ごとに`ping`を送り、本体が`pong`を返す。往復時間を遅延表示に使う |
| 切断の判定 | アプリは3秒、本体は5秒、何も届かなければ閉じる。本体側は4408を使う |
| 大きさ | 1メッセージ64 KBまで。超えたら4413で閉じる |
| 頻度 | `drive`と`head`の合計で毎秒40件まで。超えた分は捨てる |
| 接続数 | 5台まで。6台目は、認証の後に接続を確立してから4429で閉じる |

## アプリから本体へ

| `type` | 項目 | 操縦権 | 応答 |
| --- | --- | --- | --- |
| `drive` | `seq`、`linear_mps`、`angular_rps`、`ttl_ms`（最大300） | 必要 | なし |
| `head` | `seq`、`pan_deg`、`tilt_deg` | 必要 | なし |
| `control.acquire` | `request_id` | - | `ack` |
| `control.release` | `request_id` | 必要 | `ack` |
| `mode.start` | `request_id`、`mode`、`action_id`（ACTIONのみ）、`route_revision`（PATROLのみ） | 必要 | `ack` |
| `mode.stop` | `request_id` | 必要 | `ack` |
| `safety.estop` | `request_id` | 不要 | `ack` |
| `safety.ack` | `request_id`、`reasons` | 必要 | `ack` |
| `safety.release` | `request_id` | 必要 | `ack` |
| `ping` | `t` | 不要 | `pong` |

- `drive`と`head`は、数値でない値、無限大、上限を超える値を含む場合、そのメッセージを捨てます。上限に丸めて走らせることはしません。
- `seq`は`drive`と`head`で別々に数え、接続ごとに1から始めます。前回以下の値は捨てます。
- `route_revision`は、画面に出しているルートの版です。`PATROL`では省けません。本体の版と違えば`REVISION_CONFLICT`で断り、走り出しません（OQ-32）。
- `safety.ack`は、画面に出していた理由だけを送ります。その間に増えた理由は、確認済みになりません。

## 本体からアプリへ

| `type` | 項目 |
| --- | --- |
| `status` | `seq`、`mode`、`safety`、`reasons`、`allow`、`battery_v`、`battery_level`、`speed_mps`、`pan_deg`、`tilt_deg`、`controller`、`patrol`、`max_linear_mps`、`cliffs`（なくてもよい） |
| `event` | `at_ms`、`kind`、`code`、`detail` |
| `ack` | `request_id`、`ok`、`error` |
| `pong` | `t` |

| 項目 | 値 |
| --- | --- |
| `mode` | `BOOT`、`IDLE`、`MANUAL`、`PATROL`、`ACTION`、`UNKNOWN`（behaviorが応答しない） |
| `safety` | `OK`、`SAFE_STOP`、`E_STOP`、`UNKNOWN`（motiondが応答しない） |
| `battery_level` | `normal`、`low`（7.0 V未満）、`critical`（6.8 V未満）、`unknown`（分からない） |
| `controller` | `self`（この接続が持つ）、`other`（ほかの接続が持つ）、`none`（誰も持たない） |
| `patrol` | 巡回中だけ。`run_id`、`phase`（`outbound`、`returning`）、`index`、`total`、`waypoint_name` |
| `cliffs` | 今、床を検出できない位置の一覧。`front_left`、`front_right`、`rear_left`、`rear_right`。分からなければ項目がない |
| `event.kind` | `patrol.visit`、`patrol.finished`、`action.finished`、`safety.changed`、`power.shutdown` |

`controller`は、同じ状態でも接続ごとに値が違います。

- 操縦権を持つ接続が生きている間は、同じ端末の別の接続にも`other`を返します。
- 操縦権を持つ接続が切れてから10秒の間は、同じ端末には`none`、ほかの端末には`other`を返します。取り直せるのが同じ端末だけだからです。
- `none`は「取れる」という意味です。取り直すまで、操縦権の必要な要求は`NOT_CONTROLLER`になります。

behaviorが応答しないとき、`battery_v`、`speed_mps`、`pan_deg`、`tilt_deg`は`null`です。0にすると「止まっている」と誤って読めるためです。

`pan_deg`と`tilt_deg`は、首の角度が分からない間も`null`です。起動してから最初の指令で中央に合わせ、落ち着くまでと、駆動電源が切れた後がこれに当たります（OQ-11）。アプリは、`null`の間は中央（0度）を送ります。

`cliffs`は、止まっている間に「前だけ」と「前後とも」を区別するための項目です（OQ-13）。前の版の本体は送りません。知らない位置は読み捨てます。

`safety.changed`の`code`は新しい安全状態、`detail`は理由をコンマでつないだ文字列です。

`action.finished`の`code`は`completed`、`cancelled`、`disconnected`、`safety_stop`、`blocked`のどれか、`detail`はアクションの`id`です。

`patrol.visit`の`code`は`reached`、`unreached`、`not_saved`のどれか、`patrol.finished`の`code`は巡回の結果です。`detail`は、どちらも巡回の`id`です。地点の名前や計測値は、履歴のAPIで読みます。保存できなかった地点は、`patrol.visit`を`not_saved`で送ります。その地点は履歴に出ません。

`power.shutdown`は、電池が少ないため、本体がまもなく電源を切る知らせです（OQ-47）。`code`と`detail`は`null`です。電源を切る依頼の前に1回だけ送ります。届かないこともあるので、届かなければ、アプリにはいつもの切断として見えます。

アプリは、知らない`event.kind`を受けても切断せず、何も表示しません。その後の知らせも受け取ります。

映像は`/v1/video`のバイナリです。先頭16バイトに、版（1バイト）、予約（3バイト）、連番（4バイト）、撮影時刻のミリ秒（8バイト）をビッグエンディアンで置き、その後にJPEGを続けます。

- 1枚は、見出しを含めて262144バイト（256 KB）までです。大きさは640×480です。受け取る側は、1280×960を超える画像を復号しません。
- 知らない版、見出しより短いもの、JPEGでないものは捨てます。予約は、送るときは0にし、受け取るときは読み捨てます。
- 連番は、1つの接続の中では増えるだけです。behaviorが起動し直すと最初に戻るので、robot-apiは、画像を渡したことのある映像の接続を1001で閉じます。端末は、つなぎ直したら連番を数え直します。
- 撮影時刻は本体の時計です。端末の時計とは合っているとは限らないので、差を遅延として画面に出しません。
- 認証、版の確認、`ping`と`pong`、無通信での切断、5台までの上限は、操作用の接続と同じです。台数は、操作用と映像で別々に数えます。
- 映像の`ping`は、操縦している端末が生きている証拠に数えません（OQ-23）。
- 送信が3秒進まない接続は閉じます。

## エラーコード

| コード | 意味 | HTTP |
| --- | --- | --- |
| `INVALID_REQUEST` | 形式か値の範囲が不正 | 422 |
| `UNAUTHORIZED` | トークンがない、または不正 | 401 |
| `PAIRING_CLOSED` | 起動から10分を過ぎた、または5回失敗した | 403 |
| `PAIRING_FAILED` | QRコードの値が違う | 403 |
| `NOT_CONTROLLER` | 操縦権がない | 403 |
| `CONTROL_BUSY` | ほかの端末が操縦中 | 409 |
| `INVALID_STATE` | 今の状態ではできない | 409 |
| `REVISION_CONFLICT` | `revision`が古い。読み直してから保存し直す | 409 |
| `SAFETY_NOT_OK` | 安全状態がOKではない | 409 |
| `REASON_REMAINS` | 停止の原因が残っている | 409 |
| `ROUTE_INCOMPLETE` | 出発点か地点が足りない | 409 |
| `BATTERY_LOW` | 7.0 V未満で巡回を始めようとした | 409 |
| `ACTION_INVALID` | アクション定義が検証に不合格 | 422 |
| `BUILTIN_READONLY` | 標準アクションは変更できない | 403 |
| `ACTION_LIMIT` | 自作のアクションが20件ある | 409 |
| `ACTIONS_TOO_LARGE` | アクションの一覧が大きくなりすぎる | 409 |
| `ACTION_IN_USE` | 地点の警告に使用中の定義の削除、または走行の追加 | 409 |
| `NOT_FOUND` | 対象がない | 404 |
| `BACKEND_UNAVAILABLE` | behaviorかmotiondが応答しない | 503 |

```json
{ "code": "ACTION_INVALID", "message": "head.pan[3] slope 180 deg/s exceeds 120",
  "request_id": "01JG7Q6V3M8Z4T9K2N5R1W0XYB", "path": "tracks.head.pan[3]" }
```

`message`は開発者向けの英語で、画面には出しません。

## HTTPの本文

| API | 要求 | 応答 |
| --- | --- | --- |
| `POST /v1/pair` | `secret`、`device_name` | `client_id`、`token` |
| `GET /v1/info`（認証なし） | - | `robot_id`、`name`、`version`、`protocol`、`pairing_open` |
| `GET /v1/route` | - | `home`、`waypoints`、`revision` |
| `PUT /v1/route` | 同上。`revision`は取得した値 | 新しい`revision`。古ければ409 |
| `GET /v1/runs?before=&limit=` | `limit`は50まで | 新しい順の`runs`、`next` |
| `GET /v1/runs/{id}` | - | 巡回と`visits` |
| `DELETE /v1/runs` | - | 消した件数。巡回中は409 |
| `GET /v1/photos/{id}` | `Range`に対応 | JPEG |
| `GET /v1/actions` | - | `actions`。1件は`revision`と`definition` |
| `PUT /v1/actions/{id}` | `revision`と`definition`。パスと定義の`id`が違えば422 | 新しい`revision`と、保存した`definition`。断る理由は`code`で分ける |
| `DELETE /v1/actions/{id}` | - | 204。地点の警告に使用中なら`ACTION_IN_USE` |
| `DELETE /v1/clients/self` | - | 204。ペアリングを解除 |

本文は65,536バイトまでです。超えたら、読み切る前に`INVALID_REQUEST`で断ります。

アクションの`revision`は、ほかの端末が先に変えたものを、知らずに消さないための版です。

- 定義の中には入れません。保存するときは、読んだときの値を送ります。新しいものでは`null`です。省いたら422で断ります。
- 今の版と違えば、`REVISION_CONFLICT`で断ります。同じ`id`があるのに`null`を送った場合と、削除されたものへの保存も同じです。
- 保存済みのものと同じ内容なら、版を比べずに今の版を返します。応答だけが失われた後の送り直しを、ほかの端末の変更と取り違えないためです。
- 番号はアクション全体で1つを増やします。削除して作り直したものが、前と同じ版になりません。

`PUT /v1/route`の例です。`home`は出発点で、写真も計測もしません。今の版と違えば`REVISION_CONFLICT`、巡回中なら`INVALID_STATE`で、どちらも409で断ります。まだ保存していなければ、`home`は`null`、`waypoints`は空、`revision`は0です。

- `marker_id`は、出発点と地点のすべてで違う値にします。
- `warn_action_id`は、`drive`を含まない、保存済みのアクションだけを選べます。
- 保存済みのものと同じ内容なら、アクションと同じく、版を比べずに今の版を返します。

```json
{
  "revision": 3,
  "home": { "name": "出発点", "marker_id": 0 },
  "waypoints": [
    { "id": "01JG7Q7B2C", "name": "玄関", "marker_id": 1,
      "temp_min": 5, "temp_max": 32, "humid_min": null, "humid_max": 75,
      "warn_action_id": "warn" }
  ]
}
```

履歴と写真の決まりです。

- `runs`は開始した順の新しいものからで、`next`を次の`before`に渡します。続きがなければ`null`です。並びに時刻を使わないので、時刻の同期の前後でも入れ替わりません。
- `limit`が1〜50の外なら422で断ります。
- 結果は`completed`、`return_failed`、`cancelled`、`safety_stop`、`power_loss`です。
- `power_loss`の終わりの時刻は、最後に確定した時刻です。経過時間は分からないので空にします。
- 写真は、DBにある名前だけから探します。`id`からファイルの場所を組み立てません。端末や途中の機器に残らないよう、`Cache-Control: no-store`を付けます。

## プロセス間通信

ソケットは`/run/robot-base/`に置きます。4バイトのビッグエンディアンの長さと、UTF-8のJSONを並べます。1件は1 MBまでで、超えたら接続を閉じます。

### motion.sock（motiondが待ち受け）

| 向き | `type` | 項目 |
| --- | --- | --- |
| behavior → motiond | `beat` | `mode`。100 msごと |
| behavior → motiond | `velocity` | `source`、`linear_mps`、`angular_rps`、`expires_mono_ns` |
| behavior → motiond | `head` | `pan_deg`、`tilt_deg`、`max_dps` |
| motiond → behavior | `telemetry` | `safety`、`reasons`、`allow`、`speed_mps`、`yaw_deg`、`pan_deg`、`tilt_deg`、`battery_v`、`temp_c`、`humid_pct`、`ranges_m`。20 Hz |

`expires_mono_ns`は、robot-apiの受信時刻に`ttl_ms`を足した値です。3つのプロセスは同じOSの`CLOCK_MONOTONIC`を使います。motiondは、今から300 msより先の期限を300 msに切り詰めます。

`telemetry`の計測値は、取得できなければ`null`です。`ranges_m`は、数値が測定値、`"OUT_OF_RANGE"`が範囲外、`null`が故障か未取得です。

`velocity`の`source`は`MANUAL`、`PATROL`、`ACTION`です。motiondは、最新の`beat`の`mode`と一致する指令だけを使います。behaviorは、モードが変わったら周期を待たずに`beat`を送ります。

### safety.sock（motiondが待ち受け）

| 向き | `type` | 項目 |
| --- | --- | --- |
| robot-api → motiond | `beat` | なし。100 msごと。緊急停止と同じ接続とループから送る |
| robot-api → motiond | `estop`、`release` | `request_id` |
| robot-api → motiond | `ack` | `request_id`、`reasons` |
| motiond → robot-api | `result` | `request_id`、`ok`、`code` |
| motiond → robot-api | `safety` | `safety`、`reasons`、`allow`、`cliffs`（なくてもよい）。5 Hzと変化時 |

### control.sockとvideo.sock（behaviorが待ち受け）

- `control.sock`は、WebSocketの要求に`client_id`と`recv_mono_ns`を付けて渡します。ルート、履歴、アクションの読み書きは`store.*`の要求で行います。
- アクションの要求は、`store.actions.list`、`store.actions.put`（`definition`）、`store.actions.delete`（`action_id`）です。robot-apiは結果を最長5秒待ちます。
- ルートと履歴の要求は、`store.route.get`、`store.route.put`、`store.runs.list`、`store.runs.get`、`store.runs.delete`、`store.photos.get`です。写真は、中身でなくファイルの名前を返し、robot-apiが読みます。
- `mode.stop`には、`keep_patrol`を付けられます。`true`なら、操縦とアクションだけを終え、巡回は続けて成功を返します。robot-apiが、操縦権の返却と正常な切断で使います。アプリの「中止」には付けません。
- `controller.lost`（`client_id`、`recv_mono_ns`）は、操縦権を持つ接続が切れたことの知らせです。応答はありません。
- behaviorは、要求の結果を`result`（`client_id`、`request_id`、`ok`、`code`。必要なときだけ`message`、`path`、`body`）、出来事を`event`（WebSocketと同じ項目。`v`はない）、状態を5 Hzの`state`（`mode`、`speed_mps`、`pan_deg`、`tilt_deg`、`battery_v`、`patrol`）で返します。`safety`は含めません。
- `video.sock`は、4バイトの長さの後に、WebSocketと同じ16バイトの見出しとJPEGを置きます。behaviorからrobot-apiへの一方向です。
- つながっていることを「見ている端末がいる」印にします。robot-apiは、見ている端末がいる間だけつなぎ、behaviorは、つながっている間だけ画像を作ります（OQ-33）。
- robot-apiは端末ごとに最新の1枚だけを保持し、送信が遅い端末の分は捨てます。

## 二重実行の防止

1. robot-apiが、`client_id`と`request_id`の組ごとに結果を5分間、最大256件覚えます。
2. 処理中に同じ組が来たら、実行せずに最初の結果を待って返します。
3. `safety.estop`だけは毎回motiondへ渡します。何度実行しても結果は同じです。
