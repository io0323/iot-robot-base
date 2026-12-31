# シミュレーターの使い方

仮想の部屋の中で、本体のプログラム（motiond、behavior、robot-api）をそのまま動かします。必要なのは Docker（Compose v2）と Python 3.13 です。

## 起動と停止

```bash
make sim-up      # 起動。初回はイメージの作成に数分かかる
make sim-down    # 停止。登録した端末と巡回の記録も消える
```

開発用のトークンを `simulator/.env` に、ペアリングの秘密の値を `simulator/.pairing.secret` に作ります。どちらもコミットされません。

| 接続先 | 公開する範囲 | 内容 |
| --- | --- | --- |
| `http://<開発機>:8080` | 同じ LAN | 本体の API |
| `http://127.0.0.1:8090` | 開発機だけ | 部屋の状態（`/state`）、直近60秒の走行の記録（`/trace`）、故障の操作（`/faults`）、ロボットの置き直し（`/reset`）、部屋の切り替え（`/scenario`） |

部屋は `default` と、マーカーを置いた `patrol`、`patrol_cliff`、`patrol_detour` です。

```bash
curl -X POST http://127.0.0.1:8090/scenario \
  -H 'Content-Type: application/json' -d '{"name": "patrol"}'
```

## アプリをつなぐ

アプリの作り方は[開発の手引き](development.md)にあります。登録できるのは、本体の起動から10分以内です。過ぎたら `make sim-down` と `make sim-up` で起動し直します。

**アプリと本体は、同じ版で使います。版が違うと、首を操作できないなど、一部が動かないことがあります。** リポジトリを更新したら、両方を作り直してください。

| 端末 | 登録のしかた |
| --- | --- |
| スマホの実機（開発機と同じ Wi-Fi） | `make sim-qr HOST=<開発機のアドレス>` の QR コードを、「新しいロボットを登録する」から読み取る |
| Android のエミュレーター | 下のコマンドで作った文字列を、「開発用」の欄に貼り付ける |
| iOS シミュレーター | 同じ文字列の `10.0.2.2` を `127.0.0.1` に変えて、「開発用」の欄に貼り付ける |

```bash
echo "robot-base://pair?id=robot-base-01&host=10.0.2.2&port=8080&s=$(cat simulator/.pairing.secret)"
```

QR コードと文字列には、秘密の値が入っています。画面の写真や文字列を共有しないでください。

「確認しました」、「操縦を始める」の順に押し、左のスティックで走らせます。止まった後は、理由を確認するまで動きません。

貼り付け欄と、`10.0.2.2`、`127.0.0.1` への接続は、デバッグ版にだけあります。シミュレーターは mDNS を出さないので、「同じWi-Fiのロボット」には表示されません。

## 故障を起こす

```bash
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

## 結合試験

どれも、イメージを作り直して起動し、試験をして止めます。

| コマンド | 内容 | 一部だけ動かす例 |
| --- | --- | --- |
| `make sim-smoke` | 短い結合試験 | |
| `make sim-faults` | 故障の試験 F-01〜F-11（約5分） | `FAULTS="F-01 F-03"` |
| `make sim-actions` | アクションの保存、再生、中断（約3分） | `ACTIONS="P3a-05"` |
| `make sim-patrol` | 巡回と記録 | `PATROL="E-05"` |
| `make sim-video` | 映像（約20分） | `VIDEO="E-10 P4c-04"` |
| `make app-e2e` | アプリの通信の部分からの操縦、巡回、映像 | |
| `make ios-e2e` | iOS シミュレーターの画面からの操作（Mac だけ） | `CASES="testReconnects"` |

時間を測るので、ほかの重い処理を止めてから実行します。開発機の停止が原因だと記録から確かめられた失敗だけ、2回までやり直し、その回数と理由を出します。

`make ios-e2e` は、専用の端末 `robot-base-test` を作って使います。不合格のときは、部屋と本体の記録を `app/iosApp/build/ios-e2e-simulator.log` に残します。同じフォルダーの `.xcresult` には、試験で打ち込んだ登録の文字列が残ることがあります。人に渡さないでください。
