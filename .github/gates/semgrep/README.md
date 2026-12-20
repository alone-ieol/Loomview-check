# Loomview hardened版 静的検証セット（Semgrep + MobSF）

対象: `alone-ieol/Loomview-check` の `main` / コミット `7bc9e96`
（完了機能レポートの基準は `41e2366`。今回取得した `main` の先頭は異なるコミットのため、報告書の記述と差分がある可能性がある）

## 1. 何をどこまで確認したか

| 区分 | 内容 | 状態 |
|---|---|---|
| Semgrep | 9ルールを作成し、テスト（検出すべき例・検出してはいけない例）9/9 通過 | **実行済み** |
| Semgrep | 実ソース `app/src/main` をスキャン | **実行済み**（13件・ERROR 0件） |
| Semgrep | 入口検証ルールの対照実験（検証ブロックを消したコピーで発火するか） | **実行済み**（発火を確認） |
| MobSF | release APK のスキャン | **未実行**（この環境にDocker・APKが無い）。3章は期待値であり実測ではない |

## 2. Semgrep

### 実行
```bash
pip install semgrep
cd Loomview-check
semgrep --config /path/to/loomview-android.yml --metrics=off --disable-version-check app/src/main
# ルール自体のテスト（ルールと同じ場所に loomview-android.kt を置く）
semgrep --test --metrics=off --disable-version-check /path/to/semgrep/
```
`--metrics=off` はテレメトリ無効化です。公式ルールセット（`--config auto` など）は使わず、このリポジトリの主張に対応するローカルルールだけで動きます。

### 既存ゲートとの役割分担
`forbidden_patterns.sh`（grep）、`release_gate.py`（APKの権限・exported・backup）、Lint、CodeQL がすでにあります。
このルールはそれらが苦手な「意味レベル」を補います。書式違い（Java風setter、`?.`）、関数内の検証有無、設定の棚卸しです。

### 結果（`7bc9e96`、13件）

| 重要度 | ルール | 件数 | 場所 | 判断 |
|---|---|---|---|---|
| WARNING | `loomview-printstacktrace` | 5 | ThumbnailGenerator.kt:110,123,138 / LoomviewLiveWallpaper.kt:336,438 | **要対応**。「ログは debug 限定」の主張と食い違う（`printStackTrace()` は DEBUG ガードを通らない）。例外の中身にURIが含まれるかは未確認 |
| WARNING | `loomview-urldecoder-plus-semantics` | 1 | UrlPolicy.kt:71 | **要対応（影響は限定的）**。下記参照 |
| WARNING | `loomview-evaluatejavascript-nonliteral` | 1 | LoomviewLiveWallpaper.kt:342 | **受容**。引数は `buildFpsCapScript(Int)` で、`coerceIn` 済みの数値のみ埋め込む |
| INFO | `loomview-log-outside-debug-guard` | 3 | WebViewConfigurator.kt:107 / LoomviewLiveWallpaper.kt:101,410 | 3件とも URL は出していない。410 は例外オブジェクトを渡している |
| INFO | `loomview-webview-accepted-tradeoff` | 2 | WebViewConfigurator.kt:140,148 | 受容済み（`allowContentAccess=true`、自動再生）。変更時にレビューへ載せるための棚卸し |
| INFO | `loomview-persist-uri-permission` | 1 | HtmlFileRepository.kt:125 | 仮説あり（下記） |
| ERROR | 入口検証欠落 / 禁止WebView設定 / リモートフラグ漏れ | 0 | — | 問題なし |

### 指摘の詳細

**`URLDecoder` と `+`（実測済み）**
`UrlPolicy.normalize` は `URLDecoder.decode` で比較用に正規化しています。これはフォーム用のデコーダで `+` を空白にします。
`UrlPolicy.normalize` と同じ処理をJavaで再現したところ、`.../a%20b.html` と `.../a+b.html` が **同一文書と判定されました**。
影響: 別文書へのアクセスを防ぐ最後の砦で、2つの文書名が `+` と空白だけ違う場合に誤って許可します。ただし実際に読めるのは、その両方に読み取り権限（SAFの個別許可）がある場合に限るので、深刻度は低めです。
修正案: `android.net.Uri.decode`（パーセントデコードのみ）を使う。または `Uri` の各要素で比較する。`UrlPolicyTest` に `a b` / `a+b` のケースを足すと回帰を防げます。

**永続URI権限（仮説。未検証）**
ViewerActivity は exported で、Intent の `FLAG_GRANT_PERSISTABLE_URI_PERMISSION` が立っていると `recordOpened` → `takePersistableUriPermission` に進みます。
他アプリが大量の `content://` URI を永続付与つきで送ると、Androidの永続権限数の上限（古いものから押し出される）に達し、利用者が取り込み済みのファイルが読めなくなる可能性があります。上限の具体値と挙動は、実機での確認が必要です。

### Semgrepでは検出できないもの（限界）
- 入口検証ルールは「同じ関数内に `UrlPolicy.isAllowedSource` の呼び出しがあるか」だけを見ます。検証に失敗したときに中断することまでは保証しません。taintモードも試しましたが、この書き方（`when`、`?.let`、`uri != null && …` の短絡）では誤検知と見逃しが出たため採用しませんでした。
- `WebViewConfigurator.kt:220`（`(webViewClient as? X)?.documentUrl = url`）は、SemgrepのKotlinパーサが解釈できず `PartialParsing` になります。ファイルの他の部分はスキャンされますが、その1文は検査対象外です。
- SAF越境読み取り、`shouldInterceptRequest` が実際に全リクエストを捕捉するか、は静的には判断できません（動的検証へ）。

## 3. MobSF（release APK）— 期待値と合否基準

**注意**: 以下はマニフェストとリポジトリの許可リスト（`release_gate.py`）から導いた期待値で、実測ではありません。初回スキャンの結果とずれたら、ずれた項目が検証の本題です。

### 手順
1. MobSF を起動（公式READMEの手順に従う。例: `docker run -it --rm -p 8000:8000 opensecurity/mobile-security-framework-mobsf:latest`）。
2. CI の成果物 `loomview-apks` から **release APK**（`app-release-test-signed.apk`）をアップロード。debug APK は `INTERNET` が付くため対象にしない。
3. 静的解析のレポートを下表の項目で確認する。判定は「合格 / 要説明 / 不合格」。

### 合否基準（ゴール: ネットワーク遮断の前提と exported 面が、APK 側で主張どおりか）

| 確認項目 | 期待値 | 不合格の条件 |
|---|---|---|
| `INTERNET` 権限 | **無い**（マージ後のマニフェストで） | 1つでもあれば不合格。ライブラリ経由の追加もここで見つかる |
| 権限の全体 | `SET_WALLPAPER`、`SET_WALLPAPER_HINTS`、AndroidX が付ける `<pkg>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | 上記以外が増えていたら要説明 |
| `debuggable` / `testOnly` | 未設定または false | true は不合格 |
| `allowBackup` | false | true は不合格 |
| `usesCleartextTraffic` | false | true は不合格 |
| exported なコンポーネント | `BrowserActivity`（LAUNCHER）、`ViewerActivity`（意図的）、`LoomviewLiveWallpaper`（`BIND_WALLPAPER` で保護）、`ProfileInstallReceiver`（`DUMP` で保護） | これ以外は要説明 |
| ViewerActivity の intent-filter | scheme は `content` のみ。`BROWSABLE` が無い | `http(s)` / `file` / `BROWSABLE` があれば不合格 |
| URL・ドメイン・メール・秘密情報 | 想定は `schemas.android.com` 等のXML名前空間程度 | 実在のエンドポイントや鍵らしき文字列は要調査（オフライン主張との整合） |
| Trackers / Firebase | 0件 | 検出があれば不合格 |

### 見つかっても「想定内」のもの（トリアージ済み）
| MobSFの指摘（種類） | 理由 |
|---|---|
| WebView で JavaScript 有効 | 製品の中核機能。HTMLを動かすために必須 |
| `launchMode=singleTask` の警告 | 意図した設計（Viewerの再利用） |
| minSdk 26 は古いAndroidで脆弱 | 製品判断。新しい版の要件と比較して記録する |
| コード難読化なし（R8無効） | `isMinifyEnabled=false`。公開物の秘匿性は主張していない |
| 証明書: 検証用キー・有効期間1年・v1署名など | CIが使い捨て鍵（`CN=Loomview Test`）で署名するため。配布前に本番鍵で再署名した APK で再スキャンする |
| `Log` 使用・`printStackTrace` の警告 | 2章の通り。`printStackTrace` は実際に直す対象 |

## 4. 動的検証（Frida など）への引き継ぎ
静的では確定できず、実機やエミュレータで攻撃用HTMLを開いて確かめる項目です。
1. SAF越境読み取り: `allowContentAccess=true` のもとで、他の `content://` 文書を `<img>` / `fetch` / `<iframe>` / `window.open` で読めないか
2. `shouldInterceptRequest` が `content://` のサブリソースで実際に呼ばれるか（`UrlPolicy` のコメントも「保証されない」と認めている）
3. release APKでの外部通信（fetch / XHR / WebSocket / WebRTC / CSS `@import`）が全て失敗するか
4. 永続URI権限の仮説（2章）
5. `a b.html` と `a+b.html` の同一視が実際に悪用できるか
