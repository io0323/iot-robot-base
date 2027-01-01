# 開発の手引き

## 用意するもの

| 使うもの | 版 | 使う所 |
| --- | --- | --- |
| Python | 3.13（`python3.13` で動くこと） | 全部 |
| CMake、Ninja、C++17 のコンパイラ | CMake 3.25 以上 | motiond |
| JDK | 17 以上。Apple シリコンの Mac では ARM 版 | アプリ |
| Android SDK | Platform 37.1（初回のビルドで入る） | アプリ |
| Docker | Compose v2 | シミュレーター、秘密の値と脆弱性の検査 |
| Xcode | 27 | iOS のアプリ |

Android SDK が標準と違う場所にある場合は、`ANDROID_HOME` を設定します。clang-format、clang-tidy、Python の部品は、最初の `make` が `.venv/` に入れます。Gradle と C++ の部品は、最初のビルドで取ってきます。

## 検査

```bash
make check
```

生成物の更新漏れ、書式、静的解析、型、依存の向き、版、文書のリンク、単体試験、契約試験をまとめて調べます。初回は部品を取ってくるので、時間がかかります。

| コマンド | 内容 |
| --- | --- |
| `make cov-cpp` | motiond の `core` の分岐の網羅率（90%以上、安全判定は100%） |
| `make test-rpi` | 実機用の motiond を、Debian 13 の arm64 でビルドして試験（Docker を使う） |
| `make test-setup` | 実機への設置を、systemd を動かしたコンテナで試験（Docker を使う） |
| `make vuln-check` | 依存部品の脆弱性。直した版がある「重大」と「高」で不合格にする |
| `make secrets-check` | 全部のコミットに、秘密の値がないこと |
| `make licenses` | [部品のライセンスの一覧](third-party-licenses.md)を作り直す |

何をどのコマンドと CI のジョブで確かめているかは、[品質ゲート](design/35-data-ops-test.md#品質ゲート)の表にあります。結合試験は[シミュレーターの使い方](simulator.md#結合試験)にあります。

## アプリのビルド

| コマンド | できるもの |
| --- | --- |
| `make android-app` | Android のデバッグ版（`app/androidApp/build/outputs/apk/debug/`）と、署名なしの公開用 |
| `make ios-app` | iOS シミュレーター用のデバッグ版と公開用 |
| `make ios-test` | 共通の試験を、iOS シミュレーターで動かす |

どちらのビルドも、公開用に開発用の機能がないことを調べます。

## 直すときの決まり

- 上限値や時間は `protocol/constants.json` を直し、`make gen` を実行します。生成されたファイルは手で直しません。
- 版は、`robot/api/robot_base_api/settings.py`、`robot/motiond/CMakeLists.txt`、`app/androidApp/build.gradle.kts`、`app/iosApp/iosApp.xcodeproj/project.pbxproj`、`CHANGELOG.md` を同時に変えます。ずれると `make check` が不合格になります。通信仕様の版（`X-Protocol-Version`）は別です。
- 脆弱性を例外にするときは、理由と見直す日を `tools/vulnerability-exceptions.toml` に書きます。
- そのほかの決まりは [CLAUDE.md](../CLAUDE.md) にあります。
