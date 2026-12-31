# 0001：開発環境と版

- 日付：2026-12-29
- 状態：採用

## 調べた環境

| 対象 | 開発機（macOS 27.2.1、Apple シリコン） | 備考 |
| --- | --- | --- |
| JDK | JetBrains Runtime 21.0.11（ARM 版） | Homebrew の JDK 11〜25 も入っているが、すべて Intel 版 |
| Android SDK | あり。Platform 37.1 はビルド時に自動で入った | `ANDROID_HOME` は未設定。Makefile で標準の場所を補う |
| Xcode | 27.3 | |
| CMake、Ninja | 4.2.1、あり | |
| C++ コンパイラ | Apple clang 21.0.0。コンテナは Debian 13 の g++ | |
| Python | 3.13.5（Intel 版） | |
| Docker | 29.8.0、Compose v5.5.1 | |

## 決めた版

| 対象 | 設計書 | 採用 | 理由 |
| --- | --- | --- | --- |
| Kotlin | 2.5.0 | 2.5.0 | |
| Android Gradle Plugin | 未定 | 9.4.1 | Kotlin 2.5.0 の公式の互換表の上限（8.8.2〜9.4.1） |
| Gradle | 未定 | 9.8.1 | 互換表の上限（8.14〜9.8.1）。AGP 9.4 が求める 9.6.0 以上も満たす |
| compileSdk | 書いていない | 37.1 | Compose Multiplatform 1.13.0 が使う AndroidX が、37.1 以上を求める。37.0 では失敗した |
| targetSdk、minSdk | 37、28 | 37、28 | |
| Compose Multiplatform | 1.13.0 | 1.13.0 | |
| coroutines、serialization、datetime | 1.11.0、1.13.0、0.9.1 | 同じ | |
| Ktor、Koin | 3.6.3、4.2.2 | 同じ | |
| Room、KSP | 3.0.2、2.3.16 | 同じ | |
| activity-compose | 書いていない | 1.13.1 | 安定版の最新 |
| ktlint、ktlint-gradle | 書いていない | 1.8.0、15.0.1 | 安定版の最新 |
| FastAPI、uvicorn、pydantic | 0.170.1、0.58.0、2.14.4 | 同じ | |
| websockets | 書いていない | 17.4 | uvicorn が WebSocket を受けるために必要 |
| DataStore | 書いていない | 1.3.0 | P2b。設定と、暗号化したトークンの保存。KMP に対応した安定版 |
| CameraX、ZXing core | 書いていない | 1.7.0、3.6.0 | P2b。QR コードの読み取り。端末の中だけで処理し、Google Play 開発者サービスを必要としない |
| Kover | 書いていない | 0.9.11 | P2b。`domain` の網羅率（85%以上） |
| Compose の components-resources、ui-test | 書いていない | 1.13.0 | P2b。文言のリソースと、画面の試験。本体と同じ版 |
| nlohmann/json、GoogleTest | 3.12.0、1.18.0 | 同じ | SHA-256 を指定して取得する |
| toml++ | 3.5.2 | 3.5.2 | motiond が設定を読む P2 で依存に加える |

Kotlin を下げる必要はなかった。

## P5b で変えた版

| 対象 | 前 | 後 | 理由 |
| --- | --- | --- | --- |
| Gradle | 9.8.1 | 9.9.4 | 9.8 系に直した版がない「重大」と「高」の脆弱性がある。Kotlin 2.5.0 の互換表の上限（9.8.1）を超えるが、互換表は確かめた範囲を示すもので、この構成の全部のビルドと試験が通ることを確かめた |
| guava | 32.0.1〜33.4.0 | 33.7.2 | 脆弱性。CameraX が使い、Android のアプリに入る |
| Bouncy Castle、jose4j、jdom2 | 1.80.2、0.9.5、2.0.6 | 1.87、0.9.7、2.0.6.1 | 脆弱性。Android のビルドの道具だけが使う |
| FreeMarker | 2.3.32 | 2.3.35 | 脆弱性。ビルドの道具だけが使う |
| cvss（Python） | なし | 3.6 | 加えた。脆弱性の検査で、評価の点数を計算する |
| GitHub Actions の部品 | 動くタグ（`v7` など） | コミットで固定 | 何が動くかを決め、版ごとに脆弱性を調べるため |

間接の依存の版は `app/settings.gradle.kts` で指定する。求める側が新しい版になったら消す。イメージは、作るときに `apt-get upgrade` で Debian の修正を取り込む。

Kotlin 側は `app/gradle/libs.versions.toml`、Python 側は `requirements.lock` と `requirements-dev.lock`（ハッシュつき）に固定した。

## 使うのが後のフェーズになる部品

Ktor、Koin、datetime、Room、KSP、toml++ は、P1 では使わないので依存に加えない（toml++ は P2a、Ktor と Koin は P2b、Room と KSP は P3b で加えた）。組み合わせが合うことだけを、リポジトリの外に作った確認用のコードで確かめた。

- Android：Ktor（OkHttp）、Koin、datetime、KSP で生成した Room のデータベースを `data` に加え、デバッグ版のビルドに成功した。
- iOS：同じ構成（Ktor は Darwin）で、シミュレーター用のコンパイルに成功した。リンクと実行はしていない。
- Room（P3b）：アプリは OS の SQLite を使う `androidx.sqlite:sqlite-framework` 2.7.0 で動かす。端末なしの試験だけ、SQLite を含む `sqlite-bundled` 2.7.0 を使う。表の形は `app/data/schemas` に残す。
- toml++：3.5.2 で `robot/deploy/robot.toml` を読めた（Apple clang）。

## 注意すること

- **Intel 版の JDK で iOS をビルドしない。** Kotlin 2.5.0 の Kotlin/Native は Intel 版の macOS に対応しない。Rosetta で動く JDK を使うと、警告を出して iOS の対象を飛ばし、`BUILD SUCCESSFUL` と表示する。Makefile は ARM 版の JDK を選び、フレームワークができていなければ失敗する。
- CI の iOS は `xcode-27` のランナーで動かす。Kotlin 2.5.0 の互換表にある Xcode が 27.0 のため。
- アプリの `domain`、`data`、`presentation` には、試験用に `jvm()` の対象がある。エミュレーターなしで、画面の試験とシミュレーターとの結合試験を動かすためで、配るものには含まない。
