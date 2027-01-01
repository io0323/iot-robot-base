# iot-robot-base

Raspberry Pi 4 の見回りロボット（表示名：ミマワリ）と、KMP のスマホアプリ。
自走してマーカーの地点を巡回し、写真と温湿度を記録して、出発点へ戻る。

## 今の段階

プログラム先行。P1〜P5 は機材なしで進め、シミュレーターで v0.9.0 にする。実機は P6 から。
作業は、指示された `docs/prompts/` のプロンプトに従う。P2 は P2a（本体）、P2b（アプリ）の順に、P3 は P3a（本体）、P3b（アプリ）の順に、P4 は P4a（巡回と記録の本体）、P4b（巡回と履歴のアプリ）、P4c（映像の本体とアプリ）の順に、P5 は P5a（iOS のアプリ）、P5b（品質ゲート、書類、v0.9.0）の順に、P6 は P6a（部品が届く前）、P6b（届いた後）の順に分けて行う。先のフェーズの機能を先回りして作らない。

## 設計書

設計の正は `docs/design/`。全部を一度に読まず、必要な章だけ読む。

| 読むとき | ファイル |
| --- | --- |
| 版、フォルダ、名前 | `30-detail-overview.md` |
| 通信、エラー | `31-protocol.md` |
| 走行、安全判定 | `32-motiond.md` |
| 巡回、アクション、受付 | `33-behavior-api.md` |
| アプリ | `34-app.md` |
| DB、設定、シミュレーター、試験 | `35-data-ops-test.md` |
| 要件、停止距離やピン配置の根拠 | `10-requirements.md`、`20-basic-design.md` |

食い違いを見つけたら、詳細設計、基本設計、要件定義の順に優先し、食い違いを `docs/open-questions.md` に書く。

## 絶対に守ること（安全）

1. モーターとサーボに触れるのは motiond だけ。ほかのプロセスに GPIO、PWM、I2C の処理を書かない。
2. 停止した後、人の確認なしに動き出さない。再接続、再起動、原因の解消だけでは再開しない。
3. 監視回路への心拍は、制御ループの1周が正常に終わったときだけ反転する。別スレッド、タイマー、ハードウェア PWM で作らない。
4. 緊急停止は robot-api から `safety.sock` で motiond へ直通させる。behavior を経由させない。
5. 安全に関わる初期値は「危険」側にする。読めない、古い、知らない値を「安全」とみなさない。
6. 安全に関わる数値、条件、試験の合格値を、テストを通すために変えない。
7. 上限を超えた指令は捨てる。上限に丸めて走らせない。

## 依存の向き

- `app/domain` は純粋な Kotlin。Ktor、Compose、Room、OS の API を参照しない。
- `app/data` と `app/presentation` は `domain` にだけ依存し、互いに参照しない。
- motiond の `core` は `hal` のインターフェースだけを使う。時計は引数で受け取り、`core` の中で現在時刻を読まない。
- `robot_base_behavior` と `robot_base_api` は互いに import しない。共通の処理は `robot_base_common` に置く。

## 数値と通信

- 上限値と時間の正は `protocol/constants.json`。3言語の定数は `make gen` で作る。生成物は手で直さない。
- 通信を変えるときは、`protocol/schemas` と `protocol/vectors` を先に直し、その後で3言語を直す。
- 名前の末尾に単位を付ける（`linear_mps`、`ttl_ms`、`pan_deg`）。計算の中の角度はラジアン。
- 経過時間は単調時計で測る。壁時計は記録用にだけ使う。

## 名前

| 対象 | 名前 |
| --- | --- |
| Kotlin、applicationId、Bundle ID | `com.io.iot.robot.base` |
| Python | `robot_base_common`、`robot_base_behavior`、`robot_base_api`、`robot_base_sim` |
| C++ | `robot_base::core`、`robot_base::hal`、`robot_base::ipc` |
| サービス、パス、mDNS、QR コード | `robot-base` |

## コマンド

| コマンド | 内容 |
| --- | --- |
| `make gen` | 定数とテスト用データの生成 |
| `make test` | 単体テストと契約テスト（3言語） |
| `make test-rpi` | 実機用の motiond を、Debian 13 の arm64 でビルドして単体試験（Docker を使う） |
| `make test-setup` | `setup.sh` と systemd の設定を、Debian 13 の arm64 のコンテナで試験（Docker を使う） |
| `make lint` | 書式、静的解析、型の検査 |
| `make sim-up` / `make sim-down` | シミュレーターの起動と停止 |
| `make sim-smoke` | シミュレーターでの短い結合試験 |
| `make sim-actions` | シミュレーターでのアクションの結合試験 |
| `make sim-patrol` | シミュレーターでの巡回と記録の結合試験 |
| `make sim-video` | シミュレーターでの映像の結合試験 |
| `make vuln-check` / `make secrets-check` | 依存部品の脆弱性、秘密の値の混入（どちらも Docker を使う） |
| `make check` | `gen`、`test`、`lint` の検査をまとめて実行。生成物の更新漏れ、版のずれ、文書のリンク切れも調べる |

完了と報告する前に、必ず `make check` を実行する。

## 進め方

- 確認の質問で止まらず、設計書の範囲の細かい判断は自分で決めて進める。決めたことは報告に書く。
- 次の場合だけは、`docs/open-questions.md` に「論点、選択肢、推奨案」を書いて、その部分の実装を止める。ほかの部分は続ける。
  - 安全、通信仕様、DB の形、公開される名前について、設計書に答えがない
  - 設計書どおりでは動かない、または試験に合格できない
- フェーズごとに `phase/p<番号>-<内容>` のブランチを切り、PR を1つ作る。main へ直接 push しない。マージとタグの指示は人が出す。
- ブランチは `git switch --no-track -c <名前> origin/main` で切る。push は `git push -u origin <ブランチ名>` のように、相手を必ず書く。
- コミットは手順ごとに、テストが通った状態で行う。メッセージは `feat(motiond): ...` の形にする。
- テストの削除、無効化、期待値の書き換えで通さない。通らないときは、その事実を報告する。
- 実行していない試験を「合格」と書かない。環境がなくて実行できないものは「未実行」と理由を書く。

## 秘密の値

トークン、`pairing.secret`、署名用の鍵、写真をコミットしない。ログにも出さない。

## コードの決まり

- コメントは日本語で、「なぜそうするか」だけを書く。
- 例外を握りつぶさない。安全に関わる処理での失敗は、停止側に倒す。
- 制御スレッドでは、起動後のメモリ確保、ファイル操作、ログの書き込みをしない。
- 新しいライブラリを足すときは、理由を PR に書く。
