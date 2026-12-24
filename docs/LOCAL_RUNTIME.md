# AndroidローカルOpenCodeランタイム

## 目的

AndCodeは、PCへ接続しなくてもAndroid端末内でOpenCodeを起動し、PCリモート実行と同じチャット・セッション・承認UIから操作できる。

OpenCode本体はフォークしない。アプリ専用ストレージ内へLinuxユーザーランドを構築し、その内部でOpenCode公式musl配布物を実行する。

## 現在の実装

現在のAPKには、AndroidローカルOpenCodeをセットアップして利用するための次の機能が入っている。

- arm64-v8a・x86_64向けPRootランナー
- Alpine Linux 3.24.1 minirootfsのダウンロード
- OpenCode 1.19.6公式muslバイナリのダウンロード
- URL・サイズ・SHA-256を固定したランタイムマニフェスト
- 一時領域への展開と、成功後だけ本番環境へ切り替えるインストール
- Alpine内へのGit、Bash、curl、OpenSSH client、CA証明書、ripgrep、libstdc++導入
- uvとuvxの導入（仮想環境が1つのパッケージキャッシュを共有するPythonパッケージマネージャー。Alpineにはmusl版、Debianにはglibc版）
- 構文木のパッケージの導入（ファイルサーバーがKotlinの定義を構文木から読むための`tree-sitter`とその文法。Alpineにはmusl版、Debianにはglibc版）
- `127.0.0.1:4097`限定のOpenCodeサーバー起動
- Foreground Serviceによるセットアップ・起動・停止・稼働監視・自動復旧
- 未導入、導入中、起動中、停止中、稼働中、破損、未対応ABIの状態管理
- 作業先画面からのセットアップ、起動、停止、修復・再セットアップ
- 容量、空き容量、プロセスツリー全体のメモリ、PID、稼働時間、必須ツール、ログの診断画面
- 確認ダイアログ付きの完全削除。Linux環境、キャッシュ、ログ、ローカル作業領域、残留プロセスを削除
- OpenCode公式GitHub Release APIによる最新版確認、リリースノート・必要容量表示
- GitHub Release assetの`sha256:` digest、HTTPS URL、ファイルサイズを検証する更新ダウンロード
- 候補バイナリの`opencode --version`検証後だけ行うアトミック切り替え
- 更新失敗時の旧版自動復旧、直前バージョンへの手動ロールバック
- 更新・ロールバック中断時のトランザクションジャーナル復旧
- ローカルとPCリモートで共通のREST/SSEクライアント

API 36のARM64エミュレーターで、以下を実動作確認している。

```text
OpenCode 1.18.3
Git 2.54.0
Bash 5.3.9
ripgrep 15.1.0
OpenSSH 10.3p1
CA証明書
GET /global/health
モデル・エージェント取得
big-pickleによる推論
SSEによるリアルタイム応答
公式GitHub Release確認（1.18.3を最新版として判定）
アプリ専用ストレージ上の更新・ロールバックInstrumentation Test
```

現在のマニフェストはOpenCode 1.19.6を固定している。API互換性は1.18.5からのOpenAPI差分で確認済みだが、実機での再確認はまだ行っていない。

## ディレクトリ構成

```text
files/runtime/
├─ metadata.json
├─ metadata.rollback.json
├─ update-transaction.json          # 更新中だけ存在
├─ rollback-transaction.json        # ロールバック中だけ存在
├─ cache/
├─ environment/
│  └─ rootfs/
│     └─ usr/local/bin/
│        ├─ opencode
│        └─ opencode.rollback
├─ command-suite/
├─ workspace/
└─ logs/
```

PRoot本体・ローダー・必要共有ライブラリは、APKのABI別ネイティブライブラリとして配置する。AlpineとOpenCode本体は初回セットアップ時に取得するため、APKを不必要に大型化しない。

## セットアップフロー

```text
ユーザーが「この端末へセットアップ」
↓
ABI・ランタイムマニフェストを確認
↓
Foreground Serviceを開始
↓
AlpineとOpenCodeを一時キャッシュへダウンロード
↓
ファイルサイズとSHA-256を検証
↓
ステージング領域へ安全に展開
↓
Alpine内へ必須ツールを導入
↓
opencode --versionを確認
↓
環境を本番ディレクトリへ切り替え
↓
opencode serve --hostname 127.0.0.1 --port 4097
↓
/global/healthが成功したらReady
```

ダウンロード、検証、展開、ツール導入のいずれかに失敗した場合、破損状態と理由を表示し、修復・再セットアップを選択できる。診断画面ではOpenCode、Git、Bash、curl、SSH、ripgrep、CA証明書を実際のLinux環境内で確認する。

完全削除はOpenCodeとPRootのプロセスツリーを停止してから、`files/runtime`全体を削除する。API 36 ARM64エミュレーターで、削除後にOpenCode・PRoot・Foreground Service・ランタイムディレクトリが残らないことを確認している。

## 更新・ロールバックフロー

```text
公式GitHub Release APIから最新版を取得
↓
対象ABIのmusl asset、HTTPS URL、サイズ、SHA-256 digestを検証
↓
空き容量を事前確認
↓
.partialへダウンロードしSHA-256を照合
↓
候補バイナリを展開して実行権限と--versionを検証
↓
OpenCodeサーバーを停止
↓
更新ジャーナルを永続化
↓
opencode / metadata.json と候補を同一ファイルシステム上で切り替え
↓
新バージョンを起動してhealthを確認
↓
成功時は切り替えを確定、失敗時は旧バージョンを自動復旧
```

直前バージョンは`opencode.rollback`と`metadata.rollback.json`として1世代だけ保持する。手動ロールバックも同じくジャーナル付きで実行し、対象版を起動できない場合は元の版へ戻す。プロセス強制終了やアプリ中断でジャーナルが残った場合、次回操作時に整合するバイナリとmetadataの組へ復旧する。

API 36 ARM64エミュレーターでは、`targetContext.filesDir`上で実ファイルの更新切り替え、metadata更新、直前版保持、再ロールバック、ジャーナル確定をInstrumentation Testで確認している。

## 端末ストレージへのアクセス

サンドボックスが元々見えていたのはアプリ専用ディレクトリだけ（Alpine rootfsと`/workspace`マウント）で、端末内のファイルは一切見えなかった。唯一の経路はSAF取り込みで、これはツリーをアプリ領域へ**コピー**するため、エージェントは元ファイルから切り離された複製を編集していた。

全ファイルアクセス（`MANAGE_EXTERNAL_STORAGE`）を許可すると、端末のストレージがそのままサンドボックスへbindされる。

| ゲストパス | ホストパス | 用途 |
| --- | --- | --- |
| `/sdcard` | `Environment.getExternalStorageDirectory()` | 内部共有ストレージ。Androidが使う別名と同じ |
| `/storage` | `/storage` | SDカード・USBドライブを含む全ボリューム。端末固有のID（`/storage/1A2B-3C4D`）はプラットフォームと同じ綴りでしか意味を持たないため、同一パスへbindする |

- 権限が未許可の間、`DeviceStorage.bindArguments()`は空を返し、サンドボックスは従来どおり狭いまま
- bindはPRootプロセス起動時に固定されるため、許可直後に稼働中のランタイムは再起動する（`WorkspaceViewModel.onDeviceStorageAccessChanged`）
- フォルダ選択ダイアログのルートに`/sdcard`と`/storage`が並び、そのままワークスペースとして登録できる
- Android 10では`MANAGE_EXTERNAL_STORAGE`が存在しないため、`READ_EXTERNAL_STORAGE`と`requestLegacyExternalStorage`で代替する

OSの制約として、他アプリの`Android/data`と`Android/obb`は全ファイルアクセスでも読めない。また共有ストレージはFUSE上にあり、実行ビットやシンボリックリンクを保持しないため、リポジトリを`/sdcard`に置くとgitの一部操作が期待どおりに動かないことがある。恒常的な作業には`/workspace`を勧める。

## セキュリティ

PRootはサンドボックスではない。パスの見え方を変えるだけで、ゲストのプロセスはアプリと同じAndroidユーザーとして動き、アプリ自身が届く範囲に届く。以下の対策（特に`GuestFiles`）は、アプリがゲストの代わりに何かをさせられることを防ぐもので、ゲスト自体を閉じ込めるものではない。承認やコマンドルールも、エージェントに何を頼むかを決めるもので、エージェントにできることを制限するものではない。

- 端末ストレージのbindはユーザーが全ファイルアクセスを許可した場合にだけ行う
- 初回セットアップではダウンロード先URL、期待サイズ、SHA-256をマニフェストへ固定する
- OpenCode更新では公式GitHub Release APIの対象assetだけを選び、HTTPS URL・サイズ・`sha256:` digestを必須とする
- 不一致のファイルは展開・有効化しない
- アーカイブ内のパストラバーサルと危険なシンボリックリンクを拒否する
- ゲストが書き込めるツリー（rootfs、`/workspace`、Claude Codeの承認ブリッジ）内でアプリ自身が読み書きするファイルは、すべて`GuestFiles`を通す。`SecureDirectoryStream`でルートから1段ずつ`O_NOFOLLOW`で開き（`openat`/`renameat`/`unlinkat`）、途中のフォルダを含めシンボリックリンクを一切たどらない。書き込みは一時ファイル＋renameで、末尾のリンクは置き換える。マージ対象の設定ファイルがリンクなら読まずにそのまま残す（そのエージェントへのMCP登録は行われない）。ゲストが書いた要求ファイルはサイズ上限付きで読み、Claudeブリッジは要求IDがファイル名と一致するものだけを扱う
- ランタイム・プロジェクト・添付の削除と、再インストール時のホームディレクトリ引き継ぎは、リンクをたどらずリンク自体を削除・コピーする（`File.deleteRecursively`/`copyRecursively`はリンク先のフォルダへ入るため使わない）
- OpenCodeサーバーは`127.0.0.1`だけへbindする
- ランタイムはアプリ専用ストレージへ保存する
- ランタイムログへAPIキー、パスワード、Authorizationヘッダーを記録しない
- GitHubトークンはゲスト内のファイルに書かない。gitへは認証ヘルパー`git-credential-opencode`が、環境変数`OPENCODE_GITHUB_TOKEN`（なければCodex用の`GH_TOKEN`）から渡す。以前のビルドが書いた`~/.git-credentials`は、次のランタイム起動時に`GuestFiles`経由で削除する
- Androidアプリは危険操作を無条件に自動承認しない

## 追加済み（2026-07-19）

1. Storage Access Frameworkによる外部フォルダのローカル `/workspace` への取り込み
2. プロバイダーAPIキーの暗号化保存と `auth.json` 同期（起動時）
3. 公式Releaseからの更新確認・アトミック更新・ロールバックUI

## 現在残っている実装

1. 物理端末でのバッテリー・メモリ・容量計測
2. API 26 / 34 デバイスマトリクス検証

## プロバイダー認証

利用できる認証方法は、選択中のOpenCodeランタイムの `GET /provider/auth` から取得する。Androidアプリ側でOpenAIやAnthropicなどを固定定義せず、ランタイムが返すプロバイダー、APIキー方式、OAuth方式、追加質問項目を共通画面へ表示する。

### 接続方法

1. ローカルまたはリモートのOpenCode実行先を選択する。
2. 設定画面の「プロバイダー」で対象を選ぶ。
3. OpenCodeが提示した認証方法を選択する。
4. 必要に応じてリージョン、アカウント、テナントなどの追加項目を入力する。
5. APIキー方式ではキーを入力し、OAuth方式ではブラウザの案内に従う。

APIキーの登録は `PUT /auth/{providerID}`、切断は `DELETE /auth/{providerID}` を使い、選択中のOpenCode実行先へ直接反映する。Androidローカルだけでなく、Mac・Linux・Windows上のリモートOpenCodeも同じ画面から設定できる。

OpenCodeがOAuthの `auto` 方式を返した場合、Androidはブラウザを開くと同時に認証完了を待機する。`code` 方式ではブラウザで取得したコードをAndroidへ入力して完了する。OAuthトークンはAndroidアプリではなく、接続先OpenCodeが管理する。

旧バージョンでAndroidの暗号化設定へ保存したローカルAPIキーは、ランタイム起動前のブートストラップ用途として引き続き利用できる。同期処理はアプリ管理対象のエントリだけを更新し、OAuthやユーザー管理の `auth.json` エントリを保持する。

接続または切断が成功すると、プロバイダーとモデルのカタログを自動的に再取得する。

## ADB連携（無線デバッグ）

ランタイム内の `adb` から、この端末自身へ無線デバッグ接続できる。接続すると、ランタイム内のツールが端末の画面キャプチャ・UI自動操作・アプリインストール・Instrumentation Testを実行できる。ADB接続は特定のエージェントではなく、OpenCode・Claude Code・Antigravityが共有するランタイム全体の設定である。

### セットアップ

1. 端末の開発者オプションで「無線デバッグ」を有効にする。
2. 設定 →「ローカルランタイム」→「Android Debug Bridge (ADB)」カードを開く。
3. 「ペアリング」で、無線デバッグ画面のペアリングポートと6桁コードを入力する。
4. 「接続」をタップする。

### 再接続の自動化

- 接続済みポートは暗号化設定へ永続化される。ペアリング鍵はrootfsの `/root/.android` に保存され、再インストール時も引き継がれるため、再ペアリングは不要である。
- アプリ起動時とランタイムReady時に、永続化済みポートへ自動で `adb connect` を再実行する。adbサーバーはPRoot内でランタイムと共に再起動するため、再接続は毎回必要である。
- 30秒ごとのヘルスチェックが接続断を検知し、永続化済みポートがあれば自動再接続する。ポート未設定の場合は何もしない。

### ヘルパースクリプト

ランタイムの `/usr/local/bin` に次が配置される（Alpine・Debian両rootfs）。

- `android-screenshot` — 画面キャプチャ
- `android-vision` — UI要素ラベル付きアノテーション画像とJSON
- `android-app` — 他アプリの install / launch / stop / clear / logcat / list
- `android-instrument` — `am instrument` によるInstrumentation Test実行

## スケジュールMCPツール

ゲスト内エージェント（OpenCode・Claude Code・Antigravity）からスケジュール設定を参照・作成・編集・削除・有効/無効切り替え・即時実行できるようにする。スケジュールはアプリの暗号化設定に保存されており、ゲストからは直接読めないため、既存のブラウザMCPと同じ方式でファイルブリッジを介する。

- `andcode-schedule-mcp.py` が `/usr/local/bin` に入り、全エージェントのMCP設定（OpenCodeの`opencode.json`、Claude Codeの`.claude.json`、Antigravityの`mcp_config.json`）へ `and-code-schedule` サーバーとして登録される
- サーバーは `/root/.local/share/and-code/schedule-bridge/pending/<id>.json` へリクエストを書き、アプリ側の`ScheduleBridge`がポーリングして実行し、`responses/<id>.json` へ結果を書き戻す
- ポーリングは、アプリが前面にあるか、ランタイムが作業中（チャットのセッション実行・スケジュール実行など）の間だけ動く。どちらでもないときは端末がスリープでき、ゲストも止まっているため待機し、前面に戻るか作業が始まった時点で即座に処理する。ゲスト側の応答待ち（90秒）を過ぎた古いリクエストは、実行せず期限切れエラーで破棄する
- 書き込み系はスケジューリングUIと同じく暗号化リポジトリとアラーム（`ScheduleManager`）を通るため、変更はアプリのスケジュール画面へ即反映される
- 提供ツール: `schedule_list`（`scheduleId` で1件、`runs: true` で実行履歴）/ `schedule_create` / `schedule_update`（`scheduleId` と `enabled` だけならオン/オフの切り替え）/ `schedule_delete` / `schedule_run_now`。以前の `schedule_get` / `schedule_runs` / `schedule_set_enabled` も一覧には出さずに受け付ける
- エージェントは `autoAcceptPermissions` を有効（true）にできない。スケジュールごとの自動承認をオンにできるのはスケジュール画面のユーザーだけで、そうしたスケジュールのプロンプト・フォルダ・ランタイム・モデル・エージェントもブリッジからは変えられない（同じリクエストで `false` にした場合を除く。null では不可）。名前・時刻・有効/無効の変更と、自動承認を切ることはできる。なお `autoAcceptPermissions` を省略または null にしたスケジュールはアプリ全体の自動承認設定に従うため、その設定がオンならエージェントが作ったスケジュールも自動承認で動く
- ブリッジはユーザーに確認せず実行するため、実行内容を増やす変更は事後にユーザーへ知らせる。対象は `create`、実行内容か実行時刻を変える `update`（プロンプト・ランタイム・フォルダ・プロバイダ・モデル・エージェント・cron/`oneTimeAt`）、オフからオンへの切り替え（`schedule_update` の `enabled`）、自動承認をオンにしているアプリ設定へ任せる変更（`false` から null）。専用の通知チャンネル「エージェントによるスケジュール変更」に、スケジュール名・ランタイム・フォルダ・次回実行時刻を出し、実行が承認を求めない場合は警告行を付ける。何も確認しないのは、スケジュールの `autoAcceptPermissions`（null ならアプリ全体の設定）がオンのとき、または実行先ランタイムの既定の権限モードがフルアクセス（Claude Code の `bypassPermissions`、Antigravity の `--dangerously-skip-permissions`）のときで、⚠ の警告行を出す。既定の権限モードが「編集を承認」（Claude Code の既定 `acceptEdits` と Bash の事前許可、Antigravity の `--mode accept-edits`。Claude Code の「確認する」も権限フックが未導入なら `acceptEdits` で動く）なら、ファイル編集とコマンドは確認なしで実行されるので、別の文言の控えめな警告行を出す。判定は `ScheduleExecutionService` と同じ `Schedule.autoApproves` と、各ターゲットが `createSession` の隣で公開する `RuntimeTarget.sessionApproval`（権限モードの enum が持つ対応表から決まる）を使うので、警告と実際の動作はずれない。通知をタップするとスケジュール画面でそのスケジュールを開く
- 通知が許可されていない（Android 13 以降で POST_NOTIFICATIONS がない）場合も変更そのものは行われる。代わりにスケジュール一覧の該当行に「エージェントが追加」「エージェントが変更」の印が付き、スケジュールに保存される（`Schedule.agentChange`）。ユーザーがそのスケジュールを開くか編集すると消え、そのスケジュールの通知も同時に取り下げる。一覧のスイッチでオン/オフを切り替えただけでは消えない
- 削除は実行内容を減らすだけだが、元に戻せず印を付ける行も残らないため、音とヘッドアップなしの控えめな通知を出す（タップでスケジュール一覧を開く）。オフへの切り替えと名前の変更は通知しない
- `create`・`update`（オン/オフの切り替えを含む）・`delete` の応答には `userNotified` が入り、MCPツールの説明にもユーザーへ通知されることを書いてある。エージェントが変更を「気づかれずに行われた」かのように伝えないようにするため。追加・変更は通知が出せなくても一覧の印で伝わるので常に true、削除は通知を実際に出せたときだけ true
- #129 で「対象外」としていたランタイムの選び方（フルアクセスにしたランタイムへの登録）は、上の警告付き通知でユーザーに見えるようになった。拒否はしない

## 実行プロセスMCPツール

`andcode-run` コマンドと同じ常駐プロセス（開発サーバー・ウォッチャー）を、エージェントのネイティブツールとして使えるようにする。プロセスはどちらから起動しても同じ `ProcessSupervisor` が管理し、プロセス画面と通知にも同じように出る。

- `andcode-run-mcp.py` が `/usr/local/bin` に入り、OpenCode・Claude Code・Antigravity のMCP設定へ `and-code-run` サーバーとして登録される。Codex には `and-code-files` と同じく `CodexMcp` の `-c` 上書きで渡す（Codex は PRoot 内で full access で動くので、ブリッジとシェルのログ用フォルダに書き込める）
- 通信は `andcode-run` と同じ `/root/.local/share/and-code/run-bridge` のファイルブリッジ（`RunBridge`）。MCP からの要求には `"client": "mcp"` が付き、エラー文はコマンドではなくツール名で次の手順を示す
- 提供ツール: `run_start` / `run_logs` / `run_list` / `run_stop` / `run_restart` / `run_shell` / `run_shell_job` / `run_environment`
- 準備完了の判定はゲスト側（MCPサーバー）で 127.0.0.1 に対して行う。`wait_for` は `port`（接続を受け付ける）、`http`（`http_path` への GET が 500 未満。リダイレクトは辿らず、3xx も応答と数える）、`log`（出力が `log_pattern` に一致）、`none`、`auto`（既定）。プロセスが落ちたら待たずに終了コードと直近の出力を返し、時間切れ（最大100秒）ならプロセスは動かしたまま理由を返す。プロキシ環境変数は使わない
- ログカーソルは「起動ごとの世代-バイト位置」。ログの切り詰めで捨てたバイト数を数えるので切り詰め後も同じ出力を指し、再起動後の古いカーソルは新しい起動の先頭から読み直す（`reset`）。`run_logs` は `filter`（正規表現で行を絞る）と `wait_s`（新しい出力を待つ）を取る
- `port: 0` は空きポートを選んで `$PORT` として渡す
- `run_shell` は単発コマンド用（ブリッジもアプリも通さず、MCPサーバー内の bash で実行）。
  - シェルはエージェントのセッション中ずっと開いたまま。`cd` と `export` した変数は次の呼び出しに引き継がれる。コマンドは毎回ファイルに書いて `.` で読み込むので、構文エラーや `return` でシェルは壊れない。標準入力は `/dev/null`、ページャー・git の認証プロンプト・色付けは環境変数で無効
  - 読み込んだ後はシェル起動時の `set -o` と `shopt` の状態に戻し、ERR/DEBUG/RETURN の trap を外す。`set -euo pipefail` を書いたコマンドが次の呼び出しを壊さない。フォルダと変数はそのまま残る
  - `cwd` はその1回だけに効く。コマンドが `cwd` のフォルダにいるまま終われば元のフォルダへ戻し、コマンドの中で `cd` した先は次の呼び出しに引き継ぐ
  - 出力は `/workspace/.and-code/shell/` のログファイルへ書き、返すのは先頭30行・末尾60行と、その間のエラーらしい行（最大25行、前後2行ずつ付ける。収まらなければ前後の行から減らす）。エスケープシーケンスを除き、`\r` で上書きされる進捗表示は最後の状態だけ、同じ行の連続は1行にまとめる。`max_chars`（既定6000）に収まるよう先頭・末尾を減らす。全文のパスを `fullOutput` で返し、ログは最新30件を残す
  - `timeout_s`（既定60、最大110。MCPのタイムアウト120秒より短い）を過ぎても止めず、そのシェルごとバックグラウンドのジョブ（`s1` など）にして `running: true` と `job` を返す。続きは `run_shell_job` で読む（`wait_s` で最大100秒待つ、`cancel` で止める、`job` なしで一覧）。ジョブは `max_minutes`（既定30、最大240）で止め、最新10件を残す。次の `run_shell` は同じフォルダ・同じ変数の新しいシェルで動く。`on_timeout: "stop"` なら従来どおりプロセスグループごと止めて報告する
  - シェルはチャットごとに分かれる（MCP の `_meta` かブリッジのチャット ID で見分ける）。別のチャットの `cd`・変数・一時ファイルは見えず、別のチャットのコマンドの後ろで待たない。`notifications/cancelled` を受けると実行中のコマンドをプロセスグループごと止め、その要求には答えない。シェルを待っている間に取り消された呼び出しは実行しない
  - 動いているシェルは4つまで（PRoot の下では1つが数プロセスになり、Android 12以降は全アプリの子プロセスが32を超えると止められるため）。5つ目のチャットが使うと、いちばん長く使われていないシェルを止める。そのチャットの次の呼び出しは、保存したフォルダと変数で新しいシェルを立ち上げる。コマンドを実行中のシェルは止めず、バックグラウンドのジョブも続く。ログの整理はどのチャットのジョブが書いているログも残す
  - 各コマンドの後に `export -p` を保存しているので、次の呼び出しで新しいシェルが同じフォルダ・同じ変数で立ち上がる。`exit` などでシェルが終わった場合も同じ。`fresh: true` で引き継ぎを捨てて新しいシェルにする。保存先とコマンドの一時ファイルは `/workspace` の外の `~/.cache/and-code/shell/`（フォルダ0700、ファイル0600）で、トークンなどの値がプロジェクトに残らない。サーバーが終わるとき（SIGTERM・SIGHUP・標準入力の終わり）に消し、前のサーバーが残したものは次の起動で消す

- `run_environment` はアーキテクチャ・コア数・空きメモリ・`/workspace` と一時フォルダの空き容量・PRoot の下か・プロセス数と、ビルドの並列数の目安（コア数と空きメモリ700MBあたり1つの少ない方）を返す。空きメモリ1.5GB未満、空き容量1GB未満、プロセス24以上（Android 12以降は全アプリの子プロセスが32を超えると止められる）、PRoot の下ではそれぞれ注意を `note` に付ける。`tools: true` で python3・node・java・gcc・go・rustc・git・rg などが起動するかを並行して確かめ、入っているのに起動しないものを挙げる。バージョンチェックの際、各プログラムはプロジェクトではなく、AndCode独自のフォルダ（`~/.cache/andcode/ast-grep`）を作業フォルダとして実行されるため、`go.mod`、`rust-toolchain.toml`、`sgconfig.yml` などのプロジェクト内のファイルによって、プログラムの起動方法や報告内容が変更されることはない

## 組み込みMCPサーバーの遅延起動

組み込みの `and-code-*` サーバーは、どのエージェントにも `/usr/local/bin/andcode-mcp-lazy <サーバー>` として登録する（Codex は `command` と `args` の `-c` 上書き）。エージェントはチャットごとに全サーバーを起動するので、以前は使われないサーバーにも Python が1つずつ立ち上がっていた。

- `andcode-mcp-lazy` は bash のスタブで、`initialize`・`tools/list`・`ping` と、サーバーが持たない `prompts/list` などには自分で答える。答えはサーバー本体に一度だけ聞いて `~/.cache/and-code/mcp-lazy/` に保存し、キーはサーバーと同じフォルダの `andcode-*.py` すべてのチェックサム（アプリ更新でサーバー本体か、`and-code-files` が読み込むモジュールのような隣のスクリプトが変われば聞き直す）。`id` と `protocolVersion` はクライアントの値に差し替える
- ゲストのスクリプトのコンパイル済みコードは、Python自身がスクリプトの隣の `/usr/local/bin/__pycache__` に置く。Pythonはそこにあるものを実行するので、スクリプトを書き換えられる者だけが書ける場所に限り、`~/.cache` のようなキャッシュ用フォルダには置かない。アプリはスクリプトを入れ直すたび（アプリの起動ごとと、ローカル環境の準備のとき）にこのフォルダを消す（`deleteCompiledGuestScripts`）。元のファイルと照合しない印の付いた `.pyc` を置かれても、フォルダを消せるかぎり、スクリプトと同じく次に入れ直すときまでしか残らない
- それ以外の要求（ふつうは最初の `tools/call`）が来たら `exec` で本体の `python3 -I` に置き換わり、その要求を最初の1行として渡してから標準入力をそのまま読ませる。以後は間に何も挟まらない。読み取りに自信のない行（`id` がオブジェクト、`method` が2つあるなど）も本体に回す
- 待機時のメモリは本体の Python が約17〜24MB、スタブが約4MB（x86_64で計測）
- サーバー名・ツール名・登録は変わらないので、ツール名で動くアプリ側の処理（`AgentMessages` など）や権限設定はそのまま。考え方は developit/mcp-later（MIT、`THIRD_PARTY_NOTICES.md`）から。複数サーバーを1プロセスに束ねる方式（TBXark/mcp-proxy、lazy-mcp）は、ツール名が変わる・チャット間で状態を共有する・1つの不具合で全部止まる・HTTP 転送が要る、という理由で採らなかった

## ファイルブリッジの置き場所とチャットID

実行・Android・スケジュール・設定の各サーバーと `andcode-run` コマンドは、共通のモジュール `andcode_bridge.py`（`/usr/local/bin` に同梱）でアプリとやり取りする。以前は5か所に同じ処理のコピーがあった。

- ブリッジのフォルダは `/workspace/.and-code/<名前>-bridge` から、ブラウザのファイルと同じ `/root/.local/share/and-code/<名前>-bridge` へ移した。プロジェクト側のツール、`git add -A`、ワークスペース全体の検索に出てこず、フォルダは 0700、要求ファイルは 0600 で作る。Android のスクリーンショットだけは、エージェントが開けるよう `/workspace/.and-code/android-bridge/screenshots/` のまま
- `/root` は rootfs ごとに別なので、アプリ側の各ブリッジ（`RunBridge`・`ScheduleBridge`・`AgentSettingsBridge`・`AndroidControlBridge`）は rootfs（`environment/rootfs` と `environment/antigravity-rootfs`、`AgentBridgeRoot`）ごとに1つずつ動く。rootfs が無い間はフォルダの有無を1回見るだけ
- 要求には分かる限り `chat`（AndCode のチャットID）が付く。OpenCode は `tools/call` の `_meta` の `ai.opencode/sessionID`、Codex は `_meta` の `x-codex-turn-metadata` の `session_id`（AndCode が使うスレッドIDと同じ）を送るのでそれを使い、無ければプロセスの環境変数 `ANDCODE_ANDROID_SESSION_ID`（Claude Code はチャットごとのプロセスに設定）を使う。Antigravity は全チャットで1つの `agy acp` サーバーを共有するので、環境変数ではチャットを区別できず、今は `chat` が付かない。アプリ側は `BridgeChat` で読み、実行中のチャットに一致するときだけ受け取る。値が無い・一致しないときに「動いているチャットが1つならそれ」と推測はしない

## チェックポイントMCPツール

エージェントが大胆な変更を試す前にプロジェクトのファイルを保存し、うまくいかなければ一手で戻せるようにする。アプリがメッセージごとに取る復元ポイント（`ShadowSnapshots`）と同じ、ワークスペース外のシャドウgit履歴を使うので、プロジェクト自身のgitには触れない。

- `andcode-checkpoint-mcp.py` が `/usr/local/bin` に入り、全エージェントのMCP設定へ `and-code-checkpoints` サーバーとして登録される（既存インストールも起動時に補完される）
- ツール: `checkpoint_save`（ラベル付きで保存）/ `checkpoint_list`（新しい順。アプリが直近のメッセージ前に取った復元ポイントも `turn-start` として載る）/ `checkpoint_diff`（チェックポイントから今までの変更。新規ファイルも含む）/ `checkpoint_restore`（全ファイル、または `paths` だけ戻す）/ `checkpoint_delete`（エージェントのチェックポイントを1件または全部消す。アプリの復元ポイントは消さない）。`checkpoint_list` は履歴の使用容量も返す
- gitプロジェクトでの最初の保存は、プロジェクトのindexとオブジェクトを借りて始め、gitと違うファイルだけをハッシュする。借りたオブジェクトはその場で履歴へコピーするので、以後の保存・復元はプロジェクトのgitに頼らない
- エージェントのチェックポイントは `refs/checkpoints/` に置くので、アプリの `refs/snapshots/` の間引きでは消えない。ワークスペースごとに新しい30件を残す
- 除外（`node_modules`・`build` などの依存・ビルドフォルダ、gitignore対象、入れ子のgitリポジトリ、ワークスペース直下の `.and-code/` のうちアプリが書くフォルダー）はアプリのスナップショットと同じ。プロジェクト自身が置く `.and-code/actions.json` などは対象のまま。無視されたファイルを上書きする復元は何も変えずに断る
- 復元の前に今のファイルを必ず保存し、その id を `undo` として返すので、復元自体も取り消せる
- `dir` を省くとカレントフォルダ（ほかのプロジェクトの履歴を含む親フォルダなら、`dir` を求めて断る）。アプリが親フォルダの履歴を持っていればそれを使い、`paths` は `dir` からの相対として読む。`paths` を省いた差分と復元は `dir` の中だけが対象
- `dir`（省いたときはカレントフォルダ）が親の履歴から除かれる入れ子のgitリポジトリ（チャットのフォルダ内のcloneなど）の中なら、そのリポジトリの最上位を根にした専用の履歴を使う。名前はアプリと同じ付け方で、返信の `folder` がそのリポジトリを、`folder_note` が親から分かれた理由を示す。そのフォルダでチャットを開かない限り、この履歴に `turn-start` は載らない
- 復元が時間切れ・失敗したときは、直前に保存した状態へ戻してからエラーを返す。パスはワイルドカードなどを解釈せず、書いたとおりに扱う
- Antigravityは専用のDebianゲストで動くため、そこでのチェックポイントはアプリの履歴と別になり、`turn-start` は載らない
- チャットの返信の下の「元に戻す」矢印は、アプリの復元ポイントがあるときだけ出る（ランタイム自身の巻き戻しは会話も隠すため、長押しの「ここまで巻き戻す」に任せる）

## 監視MCPツール

ゲスト内エージェントが、PRのチェック完了・マージ・レビューやコメント、GitHub Actionsの実行終了、GitHubの新しい通知、URLの応答や変化、ワークスペース内ファイルの変化、`andcode-run`のプロセス終了を、自前の`sleep`ループなしで待てるようにする。確認するのはアプリ側で、GitHubトークンはゲストに渡らない。

- `andcode-watch-mcp.py` が `/usr/local/bin` に入り、全エージェントのMCP設定へ `and-code-watch` サーバーとして登録される（既存インストールも起動時に補完される）
- ブリッジは `/workspace/.and-code/watch-bridge`。アプリ側は `WatchBridge`（create/get/list/cancel）、`WatchEngine`（期限の来た監視だけを確認し、間隔・バックオフ・期限切れを管理）、`WatchChecker`／`GitHubWatchChecks`（1回分の確認）、`JsonWatchStore`（`filesDir/agent-watches.json`、終了後1日保持）
- 確認の間隔は既定でネットワーク系30秒、ローカル系10秒（最短15秒／5秒、GitHub未接続なら120秒）。GitHubは`ETag`／`If-None-Match`と通知の`If-Modified-Since`で条件付きリクエストにし、304はレート制限に数えられない。`X-Poll-Interval`とレート制限のリセット時刻に従う。エラーは間隔の倍々で最大15分まで延ばし、8回続くと失敗で終了する。オフラインのときネットワーク系は待つだけで失敗に数えない
- アプリが前面にあるか作業中の間、PRの`checks`／`merged`／`closed`／`review`監視はGitHub Event Streams（`gh event listen`の裏側のプレビュー機能。アカウントで有効化が必要）も使う（`GitHubEventStreams`、`OkHttpEventStreamTransport`）。アプリが`POST /event-subscriptions`で購読を作り、SSEを直接受ける（ゲストに`gh`もトークンも渡さない）。イベントは確認のきっかけにだけ使い、接続中はポーリングを5分ごとの予備に落とす。接続が開いたときと切れたときにも1回確認する（GitHubは取りこぼしを再送しないため）。`github.stream.end`の`reconnect`は同じ購読へ再接続、`subscription_ended`と404は作り直し、403（未有効）は6時間ポーリングだけに戻る。アプリが前面から外れると接続を閉じて購読を削除する。会話タブのコメントはイベントが無いので`comment`は従来どおりポーリング
- アプリが前面にあるか作業中の間は5秒ごとのループで確認し、それ以外は`setAndAllowWhileIdle`の非厳密アラーム（`WatchAlarmReceiver`）で1回ずつ確認する。監視のためにウェイクロックやフォアグラウンドサービスは使わない
- GitHubへのリクエストは`api.github.com`だけで、リダイレクトはたどらない。URL監視はトークンもCookieも付けない。イベントの要約はAndCodeが選んだ項目（状態、チェック名、ログイン名）だけから作り、コメント本文などの第三者の文章は含めない
- 終了すると専用チャンネル「エージェントの監視」に通知する。`wake`なら、監視を作ったチャットがアイドルになったときに続きのメッセージを送る。チャットは、OpenCodeとCodexは呼び出しのメタデータで、Claude Codeは`ANDCODE_ANDROID_SESSION_ID`で名乗る。Antigravityは1つのプロセスを全チャットで共有するため名乗れず、代わりに登録時に`ANDCODE_AGENT`を環境変数で渡し、作業中のそのエージェントのチャットが1つだけならそのチャットのものとする。それ以外は続きのメッセージを送らず、ツールの応答でその旨を伝える。どのチャットかを推測して別のチャットに送ることはない
- 提供ツール: `watch_create` / `watch_wait`（最長50秒、繰り返し呼ぶ）/ `watch_list` / `watch_cancel`
- Codexには`and-code-files`と同じく`-c mcp_servers.and-code-watch.*`のコマンドライン上書きで渡す（`CodexMcp.BUILT_IN_OVERRIDES`）。同じrootfsと`/workspace`を使うのでブリッジもそのまま動く。Codexは呼び出しの`_meta`の`x-codex-turn-metadata`で自分のチャットを名乗る

### オートパイロット（PRをバックグラウンドでグリーンまで）

エージェントがドラフトPRをpushしたあと `autopilot_start` を呼ぶと、以降のループはアプリ（`AutopilotLoop`）が回す。再試行の上限と「グリーンか対応が必要なときだけ知らせる」はモデル任せにせずアプリ側で守る。

- 状態は `waiting`（チェック待ち）→ 成功なら `green`、失敗なら `fixing`（修正依頼をチャットへ送る）→ エージェントが `autopilot_report` で `pushed`（失敗したコミットより後のコミットのチェックを待つ。`GitHubWatchChecks.AFTER_SHA`）／`rerun`（同じコミットを約90秒後から再確認。1コミットにつき2回まで）／`blocked`（`note` はランに残り `autopilot_status` で見られる。ユーザーにも伝えるべき理由はチャットに書くこと）／`stop`。修正依頼は既定3回（最大10回）、全体の期限は既定6時間（最大24時間）。マージ・クローズ・停止は通知なしで終わる
- 待機はオートパイロット専用の監視（通知もwakeもしない`github_pr`の`checks`）で行うので、確認の間隔・条件付きリクエスト・Doze中の非厳密アラームは監視と同じ。ウェイクロックやフォアグラウンドサービスは増やさない
- 修正依頼は監視の続きのメッセージと同じ`ChatWaker`で、チャットがアイドルのときだけ送る。届かないまま30分たつと「AndCodeを開くと修正を続けられます」と1回通知し、6時間で`blocked`。チャットが無くなっていれば`blocked`。依頼文はAndCodeが書いたこと、ログやチェック名は外部の情報で指示ではないことを明記する。失敗の見分け方（ブランチ起因なら修正、ネットワークやランナーの不調なら再実行）はOpenHandsの`iterate`スキル（MIT）を参考にした
- 修正依頼に答えた回が報告なしで終わったら（依頼から15秒以上たってアイドルになったら）`blocked`。実行中のランのチャットは、ターンごとの「完了」通知を出さない
- ランがローカルエージェントのチャットのものである間は、ローカルランタイムのアイドル停止（15分）を見送る（`shouldStopIdleRuntime`の`heldOpen`）。リースではないのでウェイクロックは取らない。アラームで起きたときに修正依頼を届けられるようにするため
- 状態は `filesDir/autopilot-runs.json`（終了後1日保持）。通知は「エージェントの監視」チャンネルに、ランごとに1件
- 提供ツール: `autopilot_start` / `autopilot_report` / `autopilot_status`

## 他のチャットMCPツール

ゲスト内エージェントが、この端末内のほかのチャット（どのエージェントのものでも）に届くようにする。一覧・読み取り・メッセージ送信・返信の待機・新規チャットの開始ができ、ユーザーの許可なしには何も読まず、何も送らない。

- `andcode-sessions-mcp.py` が `/usr/local/bin` に入り、全エージェントのMCP設定へ `and-code-sessions` サーバーとして登録される（既存インストールも起動時に補完される）。Codexには`and-code-files`と同じく`-c mcp_servers.and-code-sessions.*`のコマンドライン上書きで渡す（`CodexMcp.BUILT_IN_OVERRIDES`）
- ブリッジは `/workspace/.and-code/sessions-bridge`。アプリ側は `AgentChatBridge`（ポーリング）と `AgentChatService`（`feature/agentchat`）。リクエストは実行前に取り除かれ、ゲスト側の待ち（75秒）を過ぎたものは実行しない
- 既定ではオフ。Settings → Agents & runtime のスイッチ（`agentChatEnabled`）か、初回に一度だけ出る案内でオンにする。設定サーバーからは変更できない
- チャットごとの設定はToolsパネルの「Messages from agents」で Ask / Allow / Block。許可のないチャットの読み取り・送信と、新規チャットの作成はいつも承認カード（チャット・Inbox・通知）でユーザーに尋ねる。一覧は承認なし。承認はAuto-acceptの対象外で、ランタイムを切り替えても残り、10分で失効する。機能を切った後に承認されても何もしない
- `session_send` は宛先チャットが実行中でも、既定（`whenBusy: "hold"`）ではメッセージをアプリ内に保持する。承認カードはその時点で一度だけ出し、チャットが作業中であることとメッセージが待つことを示す。呼び出しはすぐ `held` と `replyTicket` を返し、ターンが終わって2秒後にチャットが空いていれば送る（ユーザー自身が待たせていたメッセージを優先するための待ち）。1つのチャットにつき最大3件（4件目は承認を求める前に拒否）、最大30分保持する。`whenBusy: "steer"` は実行中のターンへ渡す（Claude Code、Codex、新プロトコルの OpenCode サーバー。それ以外では保持される）。`whenBusy: "refuse"` は従来どおり `busy` を返し、何も保持しない。エージェントがターンを中断することはない（保持と送信は `AgentChatHolds`）。エージェント間の往復は、やり取りされたメッセージが既定で15通を超えると拒否する（Settings → Agents & runtime の「エージェント間のメッセージ数」で1〜30。`agentChatMaxHops`。エージェントは変更できない）。1つのチャットには5分間に、この上限の半分（切り上げ、最少4通。既定では8通）までメッセージを受け取れる。2つのエージェントが応答し合うと各チャットには1つおきにメッセージが届くため、上限までのやり取りがレート制限で切れないようになっている。拒否された同じ依頼は5分間は再び尋ねない
- 送信したエージェントには `replyTicket` が渡り、`session_wait` でその返信を1回だけ取得できる（読み取りの許可は不要）。呼び出しは60秒で一度戻り、まだの返事は `pending_approval` / `running` / `held` として伝える（保持されたメッセージが送られなかったときは `dropped` とその理由）
- 画面にないエージェントで始まったターンは `AgentChatRuns` が終了まで見守り、終了時にそのチャットを終了済みにして通知する
- `session_ask` は、宛先チャットをコピーし、そのコピーに質問して、コピーを削除する。宛先のチャット自体には何も追加せず、実行中でも待たずに使える（`askAside`。サイドクエスチョンに対応するエージェントのみ）。承認は読み取りと同じ。回答が呼び出しの時間内に来なければ `running` と `replyTicket` を返し、`session_wait` で受け取る（チケットは10分間有効。読み取りを許可されたチャットは何度でも聞ける）
- 提供ツール: `sessions_list` / `session_read` / `session_send` / `session_wait` / `session_create` / `session_ask`

## 言語サーバー

`and-code-files` のコードナビゲーション（`files_find_references`、`files_find_symbol` の `at`、`files_impact`、
`files_call_path`）が使う言語サーバーを、ユーザーの操作でまとめて導入する（`GuestLanguageServers.kt`）。
初期状態では何も入らない。

- **導入元**: ローカルランタイム画面の「言語サーバー」と、初回セットアップの開発ツールのチェックボックス
  （OpenCode、Claude Code、Codexのいずれかを選んでいるときだけ出る。Antigravityのみでは使えないため）。
  どちらもユーザーが選んだときだけダウンロードする。ローカルランタイム画面のカードは、共有サンドボックスで動く
  エージェント（OpenCode、Claude Code、Codexのいずれか）が導入済みのときだけ出る。設定のスイッチも同じ条件で出る。
- **入るもの**（OpenCode、Claude Code、Codexが使う共有のAlpineサンドボックス）: Alpineパッケージの `gopls`、
  `rust-analyzer`（ワークスペースを読むのに要る `cargo` と `rust-src` を含む）、`lua-language-server`、
  `clangd`（`clang22-extra-tools`）、`npm`、`openjdk17-jre-headless`。npmからは固定バージョンの
  `pyright@1.1.414`、`typescript-language-server@6.1.0`、`typescript@5.9.2`。`kotlin-language-server` は
  配布パッケージがないため、上流リリース1.3.13の `server.zip` をSHA-256で照合して展開する。
- **Kotlinの起動スクリプト**: アーカイブ添付のものは `PATH` や `JAVA_HOME` の `java` を使う。AndCodeは
  インストールしたJDK 17を明示した起動スクリプトを `/usr/local/bin/kotlin-language-server` に置くので、
  後から追加された起動できないJDK（下記の `openjdk21` など）に引きずられない。
- **サイズ**: 開発ツール入りなら約0.8 GB、開発ツールなしなら約1.4 GB（ダウンロードは約0.5 GB）。
- **失敗したとき**: ランタイムの再構築に合わせて導入する場合は、サーバーの失敗でランタイム全体を失わせない。
  メタデータの `languageServersInstalled` は偽のままで、失敗は `language-servers-install` 操作として表示される。
  ローカルランタイム画面から導入する場合は他の任意コンポーネントと同じく、状態を戻して失敗を報告する。
- **AntigravityのDebian環境には入らない**。Debian 12には `rust-analyzer` や `lua-language-server` の
  パッケージがなく、同じ揃えにできないため。
- **言語サーバーと構文木は別のもの**。次の節の構文木のパッケージはサーバーを起動せず、このスイッチとは
  無関係に効く。
- **設定のスイッチ**: 「インストール済みの言語サーバーを使う」は、サーバーが1つもない状態ではオンにできず、
  ローカルランタイムへの導入を促す。AndCodeが導入したものか、ユーザーが自分で入れたものかは問わない。

## 構文木のパッケージ

`and-code-files` は、ゲストのPythonが `tree-sitter` とKotlinの文法パッケージ `tree-sitter-kotlin` を
import できるとき、Kotlinファイルの定義を行パターンでなく構文木から読む。バッククォートで名づけられた
テスト関数、`companion object` とそのメンバー、クラスのプロパティ、トップレベルの値が定義になり、
それぞれの終わり行が正確になる。言語サーバーは使わない。プロセスを常駐させず、ビルドも走らせない。
同じファイルの解析から、`files_callees` はKotlinの定義が呼び出すものを読む。ラムダの中の呼び出しはその定義の
ものと数える。名前だけで呼ばれたものが、スコープ内の同じ名前の呼べる値（型が関数の引数や値、ラムダ、関数参照、
ラムダの引数）であるときは、クラスのメソッドの呼び出しとは取らない。この読み取りはツールが最初に
尋ねたときに1度だけ行われ、定義と同じくサーバーの生存中は保持される。木に判別できないことは、従来どおり
行パターンの証拠で決める。

同じ読み取りから、`files_find_references` はKotlinの定義に届く使用だけを列挙し、それぞれがどの定義の
中にあるかを添える（呼び出しでないもの、関数参照や値の読み取り、型名は `uses` と書く）。名前に触れる
だけで定義に届かない行（同じ名前の別の定義の使用、スコープ内の同じ名前の値、コメント、文字列）は
その数だけを末尾に示し、`text: true` で全行を列挙する。定義をimportする行はその定義の使用として列挙する。
多くのファイルに書かれた名前では、読み取りに時間の予算があるため、負荷によってその数が呼び出しごとに
変わりうる。返信は木から読んだファイルの数を述べる。
`file` と `line` で名前の同じ定義から1つを選べる。言語サーバーがオンでもその名前を尋ねるサーバーがなければ、
使わなかった理由に続けて同じことを述べる。
`files_impact` も各呼び出しを同じように置き、ラムダの中の呼び出しはその定義のものと数える。問うた定義の
ファイルは、木を読む時間の予算が尽きて行パターンがそれを見つけたときも木から読み直され、最初の呼び出し
から正確な行範囲を持つ。文法が読み誤った部分を含むファイルでは、読み取りが使用として保持しない行を行パターンが
答える。木のないファイルと同じである。レシーバーに束縛された関数参照（`store::save`、`this::save`）は
参照として読まれ、何に束縛されているかを保持する。

Javaの文法 `tree-sitter-java` もimportできれば、Javaファイルも同じように読む（`andcode-files-syntax-java.py`）。
フィールド、修飾子のないメソッド、メソッドの中で宣言された型が定義になる。使用の行き先は、レシーバーの宣言された型と
importで決める。`Instant.now()` や `Math.max()` のようなJava自身の型の呼び出しは、プロジェクトの同じ名前のメソッドの
ものとは数えない。名前だけの呼び出しと `super` は、内側のクラスから順に、継承したメソッドも別のファイルまで
たどって決める。オーバーロードは、渡す引数の数と、リテラルやローカル変数のように型が分かる引数で選ぶ。
`files_find_implementations` がオーバーライドとするのは引数の型が合うメソッドだけで、型パラメータには
プリミティブ以外のどの型も合うとみなす。
アプリが導入するアーカイブに入るのは `file-tools-deps-v2` からで、それまでは従来どおり
行パターンで読む。

`tree-sitter-typescript` と `tree-sitter-javascript` もimportできれば、TypeScript、TSX、JavaScriptのファイルも同じように
読む（`andcode-files-syntax-js.py`）。メソッド、フィールド、定数やオブジェクトに入れた関数、`prototype` や `exports` に
置いた関数が定義になる。使用の行き先は `andcode-files-js.py` が決める。ブロックのスコープ、import、`export { } from` と
`export *` をたどり、レシーバーは書かれた型（JavaScriptではJSDocの型）でたどる。読むのはその道筋にあるファイルだけで、
全体の索引は作らない。書かれていない型（型検査でしか分からないもの）は推測せず、従来の行パターンの重みを使う。
同じく `file-tools-deps-v2` のアーカイブから入る。

- **導入元**: どの配布版にもパッケージがなく、PyPIには電話のゲスト（Alpine arm64）向けのビルドがなく、
  1つのCPython向けにビルドしたwheelは別のバージョンでは読めないため、このリポジトリのCI
  （`.github/workflows/file-tools-deps.yml`）がPyPIとcrates.ioのソースからビルドする。`file-tools-deps-vN` タグの
  プリリリースに、ゲストごとのアーカイブ（AlpineとDebian、arm64とx86_64、各約2.5 MB）が添付される。
  tree-sitter 0.27.0 はCPython 3.11から3.15のそれぞれ向けに、文法は安定版ABI向けに1つ。
  同じアーカイブには、Java、Python、JavaScript、TypeScript、Go、Rust、C、C++、C#の文法も含まれる。
  ファイルサーバーは、現時点ではこれらを使用していない。
- **導入**: 初回セットアップのパッケージ導入に、tgrepやuvと同じ形のベストエフォートのステップが続く
  （`GuestSearchTools.kt`）。アーカイブをダウンロードしてSHA-256で照合し、`/usr/local/lib/andcode/syntax`
  に展開する。バージョン、リリース、4つのダイジェストはアプリに固定されている。
- **あとから補う**: このパッケージが導入に加わる前にセットアップされた環境や、ダウンロードが
  スキップされた環境は、アプリ起動時のチェック（`GuestToolUpdate.kt`）がアーカイブの最後のファイルを
  見て、tgrepやuvと同じようにあとから導入する。古いバージョンのパッケージが入っている環境にも、このチェックが
  新しいバージョンを導入する。
- **無いとき**: Pythonがどちらかのパッケージをimport できなければ、ファイルサーバーは従来どおり
  行パターンでKotlinを読む。`ANDCODE_SYNTAX=off` で構文木による読み取りを止められ、
  `ANDCODE_SYNTAX_HOME` で別のフォルダを指せる。
- **サイズ**: 約20 MB（CPython 5つぶんのバインディングと10の文法）。ランタイム環境の `/usr` の中で、キャッシュではない
  （ストレージ画面の「空にする」の対象にはならない。環境を作り直せば消え、また導入される）。
- **AntigravityのDebian環境にも入る**。同じステップがその導入の末尾に置かれ、起動時チェックも見る。Debian 12の
  Python 3.11は`cp311`を読む。言語サーバーと違い、配布パッケージに依存しないため。

## 設定MCPツール

ゲスト内エージェント（OpenCode・Claude Code・Antigravity）に頼むだけで、AndCode自体の設定変更と、全エージェント共通のMCPサーバー管理ができるようにする。設定はアプリの暗号化設定に保存されておりゲストからは直接読めないため、スケジュールMCPと同じファイルブリッジ方式を取る。

- `andcode-settings-mcp.py` が `/usr/local/bin` に入り、全エージェントのMCP設定へ `and-code-settings` サーバーとして登録される（既存インストールも起動時に補完される）
- サーバーは `/root/.local/share/and-code/settings-bridge/pending/<id>.json` へリクエストを書き、アプリ側の`AgentSettingsBridge`が実行して `responses/<id>.json` へ書き戻す。ポーリングの条件、期限切れリクエストの破棄はスケジュールブリッジと同じ
- 設定の項目・型・取り得る値・範囲・既定値は `AgentSettingsCatalog` に宣言されており、`settings_list` で実行時に取得できる。書き込みは入力を検証してから `AppPreferencesRepository` を通すので、画面は即時に追従する。`settings_set` に `values` で複数件を渡すと全件を検証してから適用し、1件でも不正なら何も変更しない
- カテゴリ: `model`（モデル・エージェント選択、お気に入り、非表示）/ `appearance`（テーマ・フォント・言語）/ `chat` / `sessions`（ピン留め、自動アーカイブ）/ `runtime` / `voice`（TTS・ウェイクワード）/ `security`
- **エージェントからは読み取り専用**: 権限リクエストの自動承認（`autoAcceptPermissions`）、ゲストブラウザの操作許可（`guestBrowserAgentControlEnabled`）、アナリティクス（`analyticsEnabled`）は、エージェント自身の権限を広げる／ユーザーの同意が前提なので、ユーザーがアプリの設定画面で変更する。マイク権限とサービス起動が要るウェイクワードの有効化（`wakeWordEnabled`）も同様。言語サーバーの利用（`languageServersEnabled`）も、オンにすると読み取り専用ツールがプロジェクト内のサーバー（`node_modules/.bin` や `.venv/bin`）を確認なしで起動するため同様。サーバー自体は、ユーザーがローカルランタイム画面または初回セットアップから導入する（「言語サーバー」の節）。`settings_list` では `writable: false` と理由が返る
- APIキー（TTS）は書き込み専用で、読み取りは設定済みかどうか（`isSet`）しか返さない
- MCPサーバー管理: `mcp_servers_list` / `mcp_server_add`（ローカルは `command` のargv、リモートは `url`）/ `mcp_server_remove`。3エージェントそれぞれの設定ファイル形式で全rootfs（Alpine・Antigravity）へ書き込む。組み込みの `and-code-*` サーバーは置換・削除できない。環境変数の値とヘッダーは一覧に出さない。反映は各エージェントの次のセッション開始時
- 提供ツール: `settings_list`（`key` で1件）/ `settings_set`（`key`+`value`、複数件は `values`、既定値へ戻すのは `reset: true`、リストの追加・削除は `add` / `remove`）/ `mcp_servers_list` / `mcp_server_add` / `mcp_server_remove`。以前の `settings_get` / `settings_set_many` / `settings_reset` / `settings_update_list` も一覧には出さずに受け付ける

## 組み込みターミナル

ワークスペースのターミナルアイコンから開く、サンドボックス内の対話シェル。1コマンドごとに起動して30秒で打ち切る方式ではなく、画面を開いている間はシェルが常駐する。

- **PTY**: AndroidのJavaからptyは開けないため、Claude Code・Antigravityのサインインと同じく、サンドボックスの `/usr/bin/script -qefc` にptyを確保させる（`LocalTerminalLauncher`）。シェルは本物の制御端末を持つので、行編集、パスワード入力（エコーなし）、`isatty` 判定、`Ctrl+C`（ptyがSIGINTへ変換）が動く
- **サイズ**: `script` はパイプ相手だとウィンドウサイズを0x0と報告するため、起動時に `stty rows/cols` で画面から測った文字数・行数を設定する。起動後に画面サイズ（回転など）が変わっても、起動済みシェルのサイズは変わらない
- **開始ディレクトリ**: 開いたワークスペースのパス（サンドボックス内の絶対パス）。`cd` できなければ `/root`。ワークスペース用の `/workspace` もバインドされる
- **出力**: ストリーミングでANSI解釈し（`AnsiTerminalEmulator`）、SGRの色（16色・256色・トゥルーカラー）、`\r` による行の上書き、行内編集、画面クリアを扱う。スクロールバックは最大10,000行で、古い行から捨てる
- **入力**: 入力欄の内容をEnter付きで送る。ソフトキーボードにない `Esc` / `Tab` / `Ctrl+C` / `Ctrl+D` / 矢印キーは入力欄の上のキー列から送る。Tab と矢印キーはシェルの行編集に作用するので、入力欄に残っている文字を先にシェルへ送ってから送る（シェルは入力欄の文字をまだ知らないため）。出力の追従は、指でスクロールして末尾から離れると止まり、末尾へ戻すか、送信・キー送信・クリアをすると再開する。マウスホイールやTalkBackのスクロールは追従の解除として扱われない
- **開発サーバーの検出**: 出力に出た `http://localhost:5173/` 形式のURL（`localhost` / `127.0.0.1` / `0.0.0.0` / `[::1]`）や `listening on port 3000` のような行から、**ポート番号だけ**を拾う（出力のホスト名は使わないので、出力でアプリ内ブラウザの行き先を変えられない）。拾っただけのポートは出さない: 入力したコマンドのエコーにも `curl http://localhost:8080` のようなURLが含まれるため、`127.0.0.1` か `::1` へのTCP接続が実際に通ったものだけを、ターミナル上部のチップ（`:5173`）として表示する。押すとアプリ内ブラウザで `http://localhost:PORT/` を開く（`DevServerDetector` / `DevServerTracker` / `LoopbackDevServerProbe`）。`/proc/net/tcp` はAndroid 10以降アプリから読めないので、接続確認で判断する
  - 確認は2秒ごと。連続2回失敗すると「停止」表示（押せない）になり、約30秒応答がなければチップを消す。出力にサーバーの記述が現れるまで確認は始めず、記述がなければ何も動かない。同時に追うのは8ポートまで。満杯のときは、一度も応答していない最も古い候補（コマンドのエコーや途中で切れた断片）を押し出して新しいポートを入れる。一度応答したポートは押し出さない
  - 調べるのは画面末尾200行のうち、前回から新しく書かれた・書き換わった行だけ。一度に200行以上流れる出力の手前にあるURLは見落とす。画面に残っている古いURLが、忘れたサーバーを呼び戻すことはない
  - 画面幅で折り返された行（幅いっぱいまで埋まった行は次の行に続くとみなす）は、つなげてから調べる（`WrappedLines`）ので、`python -m http.server` のバナーのようにURLが折り返し位置をまたいでも検出できる。行がまだ続くかもしれない間は、行末の数字を（ポートの前半かもしれないので）ポートとして読まない。「幅いっぱい＝続く」は行の長さからの推定で、エミュレータが折り返したかどうかの記録ではない。ちょうど幅で終わって改行された行も次の行とつなげるため、そういう行の末尾のポートが次の行の頭の数字と一緒に読まれることがある（応答しない候補は押し出されるか約30秒で消える）
  - シェルが終わるとチップも消える。エージェントなど、ターミナル以外から起動したサーバーはここには出ない（アプリ内ブラウザのURL欄に直接入力する）
- **ライフサイクル**: 画面を閉じるとシェルと配下のプロセス（開発サーバーなど）を終了する。PRoot本体だけをkillしてもゲスト側の `script` / `bash` は残る（`--kill-on-exit` はPRoot自身が終了するときにしか効かない。`ProcessTree.kt` の実機検証メモ参照）ため、`/proc` から子孫を辿って末端から順にkillする（`killProcessTree`）。画面を閉じるのはUIスレッドなので、このkillはバックグラウンドスレッドで行う
- **電力**: シェルが生きている間は、ランタイムの作業リースを保持し、端末がサスペンドしないようにする。バックグラウンドでプロンプトに居るだけでも保持し続けるので、使い終わったら画面を閉じる。ランタイムの排他ロックはプロセス起動の間だけ取り、シェルの常駐中は取らない（更新が閉じるまで待たされないため）
- **ランタイムの停止・再起動との関係**: OpenCodeランタイムの停止・再起動・クラッシュ後の再起動は、ランタイムディレクトリを含むPRootプロセスをまとめてkillする（`LocalRuntimeProcessLauncher`）ので、開いているターミナルのシェルも終了する。その場合は「セッションが終了しました」と再起動ボタンが出る。ランタイムの更新・削除とターミナルの調停は今のところない
- **非対応**: `vim` や `htop` のような全画面プログラム（代替スクリーン、スクロール領域、マウス）、ウィンドウサイズ変更の追従、カーソル位置の問い合わせ応答（`ESC[6n`）。未知のエスケープシーケンスは無視され、文字としては表示されない
- **既知の制限**: 全角文字（CJK）も1セルとして数えるため、日本語を入力中のreadlineの行編集（`\b` などで戻る位置の計算）や、日本語を含む行の上書きで表示がずれることがある。OSC/DCS文字列は `BEL`・`ESC`・`CAN`・`SUB` でしか終わらないので、バイナリを `cat` すると次の `ESC` まで出力が欠ける。異なるSGRスタイルは4,096種類までしか保持せず、それを超えた分は既定スタイルで描く。CSIの数値パラメータは9,999に丸める（信頼できない出力でオーバーフローさせないため）
- **対応しない前提**: PRoot環境はJVMを実行できない（下記「Android上の制約」）。Gradleの実行を目的にしたものではなく、対話シェルを提供するだけである

## エージェントが共有するツールとキャッシュ

- `localRuntimeEnvironment()`がエージェント、組み込みターミナル、コマンド実行に与えるPATHは`/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin:/root/.local/bin`（`GuestProfile.kt`の`GUEST_AGENT_PATH`。Antigravityも同じ値。ログインシェルが読む`/etc/profile.d/android-code.sh`も同じ値で、古い値を書かれたプロファイルはアプリの起動時に`updateGuestProfile()`が更新する。インストーラー自身のスクリプト、ツール更新、言語サーバーは意図的に狭いPATHを使う）。最後の`/root/.local/bin`は`uv tool install`や`pip install --user`がコマンドを置く場所。システムのプログラムを差し替えないよう末尾に置く。`/usr/local/bin`は環境の更新で置き換わるが、`/root`は引き継がれるので、導入済みツールのコマンドは更新後も残る。
- uvのキャッシュは`/root/.cache/uv`（`uvx`が作る環境もここ）、恒久導入したツールは`/root/.local/share/uv/tools`、導入したPythonは`/root/.local/share/uv/python`。変数では固定しておらず、`localRuntimeEnvironment()`が設定する`XDG_CACHE_HOME`と`XDG_DATA_HOME`に従うuvの既定値。
- ストレージ画面は`/root/.cache/uv`をキャッシュとして計上するが、空にはしない。PRootの`--link2symlink`により、uvが導入したものはキャッシュへのリンクになる。`uv cache clean`もフォルダーの削除も、1つのツールで確認した範囲では、`uv tool install`で導入済みのツールを起動できなくした（uv 0.14.0。`uv tool install --reinstall TOOL`で復旧）。`uvx`で実行したツールは次回に再取得されるだけ。
- Antigravityは独自のDebian環境で動くため、その`/root`とキャッシュ（`antigravity-rootfs/root/.cache/uv`）は別物で、ストレージ画面では環境と合わせて計上される。
- `localRuntimeEnvironment()`は、ログインシェルのプロファイルと同じく、ビルドツールの置き場所も変数で固定する（`GuestProfile.kt`の`GUEST_TOOL_FOLDERS`）。`GRADLE_USER_HOME=/root/.gradle`、`CARGO_HOME=/root/.cargo`、`npm_config_cache=/root/.npm`、`PIP_CACHE_DIR=/root/.cache/pip`、`ANDROID_HOME`と`ANDROID_SDK_ROOT`は`/root/android-sdk`。前の4つは`HOME=/root`なら各ツールの既定と同じ場所だが、ツールが既定を変えても、プロジェクトが別の`HOME`を渡しても、`/root`（更新で引き継がれる。`/usr`は置き換わる）を出ないように名指しする。Android SDKはそれまで`android-build-setup`の中でしか場所が決まっておらず、変数があれば`local.properties`は要らない（`--sdk-dir`で別の場所に入れたときは、プロジェクトごとに`ANDROID_HOME`をexportする）。古い環境のプロファイルは、アプリの起動時に`updateGuestProfile()`が足りない行だけを末尾に書き足す。既に書いてある変数は、誰が書いた行でもそのまま残す。書いてあるとは、インデントの後に`export`で始まる行が`NAME=`を代入していることで、1行でいくつ代入していても、`export`の後にタブがあっても、値を書かない`export NAME`でも数える（`GuestProfile.kt`の`withToolExports`）。
- ストレージ画面は`/root/.gradle/caches`と`/root/.cargo/registry`をキャッシュとして計上し、キャッシュのクリーンアップで空にする。PRootの`--link2symlink`の下でも、この2つはキャッシュからコピーするだけでリンクは張らない。空にしたあと、前にビルドしたものはそのまま動き、次のビルドは取り直す（Gradle 8.14.4とCargo 1.96.1で、依存関係を1つ持つ素のGradleプロジェクト（AGPを使わないJavaプロジェクト）とCargoプロジェクトを1つずつビルドして確認。Androidビルド（AGP）が作るキャッシュと、動いているGradleデーモンの下でのクリーンは未確認）。`/root/.gradle/wrapper`（ラッパーが落とすGradle本体。バージョンごと）は計上のみで空にはしない。`~/.gradle/gradle.properties`（`android-build-setup`が`android.aapt2FromMavenOverride`を書き込む）と`/root/.cargo/bin`（`cargo install`の導入先）は環境の残りとして計上され、画面のどこからも消せない。
- Android SDK（`/root/android-sdk`）とuvのツールとPython（`/root/.local/share/uv/tools`、`/root/.local/share/uv/python`）は「エージェント」として計上する。空にはしない。
- エージェントへの指示は`andcode-tools`スキルと、エージェントコンテキストの「Tools and environments」節。`/tmp`に1回限りの仮想環境を作らず、`uvx TOOL`、`uv run --with PACKAGE python`、`uv tool install TOOL`を使う。ビルドツールについても同じスキル（「Build tools」節）に、キャッシュをプロジェクトや`/tmp`に移さないこと、Androidは`android-build-setup --accept-licenses`を、ユーザーが同意したあとに一度だけ実行することを書いてある。

## Android上の制約

Androidローカル実行はPCの完全な代替ではない。

適する用途:

- 小規模リポジトリの調査・編集
- Git操作
- 軽いスクリプト実行
- ドキュメント作成
- 簡易テスト

対象外:

- Docker
- Android Emulatorの内側から別のAndroid Emulatorを動かすこと
- iOSビルド
- JDK 21（`openjdk21`）を使う処理（起動できない。下記参照）
- 長時間の高負荷処理

JDKはバージョンによって挙動が異なる。

- `openjdk21` はランタイム内で起動できない。HotSpotは起動時に `mmap` で書き込み可能なページを確保し、`mprotect(PROT_EXEC)` でそのページを実行可能にできるかを確認する。JDK 21ではそのページが読み書き可能なため、カーネルはそれをすぐ上のマッピング、つまり確認を行うスレッドのスタックと結合する（JavaランチャーはCライブラリの種類にかかわらず、ガードページなしでこのスレッドを作成する。muslでは、そのスタックは単純な読み書き可能なマッピングとなり、カーネルは隣接するマッピングと結合できる）。AndroidのSELinuxポリシーはプロセスが自身のスタックを実行可能にすること（`execstack`）を一切許可しないため、`mprotect` はEACCESで失敗し、Javaは「Failed to mark memory page as executable - check if grsecurity/PaX is enabled」で停止する。AndroidにPaXはなく、このヒントは誤りである。この確認を省く `-XX:` オプションはない。JDK 17ではページを書き込み専用で確保するため、スタックと結合されず、実行可能にすることも許可される（Androidはアプリに `execmem` を許可している）。そのため確認を通過する。
- `openjdk17`（`/usr/lib/jvm/java-17-openjdk`）はランタイム内で起動し、Gradle・Kotlin/Javaコンパイル・D8・apksignerが動作したという報告がある（Xiaomi 24117RN76E 1台での報告であり、全端末での保証ではない）。`gradle` パッケージは `openjdk21` に依存し、Alpineの `java-common` は `default-jvm` を、ひいては `/usr/bin/java` を、インストール済みの最新のJDKに向ける。そのためAndCodeは、自らパッケージをインストールした後（ランタイムのセットアップ時と開発ツールの追加時）と、ランタイムを開くたびに、`/usr/lib/jvm/forced-jvm` を `java-17-openjdk` に、`default-jvm` を `forced-jvm` にリンクする。これで以前にセットアップしたランタイムも直る。`java-common` はその後のインストールやアップグレードでも `forced-jvm` に従い続ける。それでも別のJDKを使う場合は、`forced-jvm` をそのJDKに向ける（例: `ln -sfn java-<version>-openjdk /usr/lib/jvm/forced-jvm`。前述のとおり、JDK 21は起動しない）。AndCodeは既にある `forced-jvm` をそのまま残すが、再構築したランタイムでは再びJDK 17に向ける。ランタイムは `JAVA_HOME=/usr/lib/jvm/java-17-openjdk` も既定で設定している。別のシェルから使う場合は同じ値を設定する。

arm64でAndroidアプリをビルドする場合の注意:

- `android-build-setup --accept-licenses` を一度実行する。`$ANDROID_HOME/licenses/` へライセンスを配置し（Android SDK Licenseへの同意になるため、フラグ指定がなければ何もしない）、arm64ではSHA-256を検証した静的リンクのaarch64版 `aapt2`（Google公式はarm64 Linux版がなく動かない）を取得して `~/.gradle/gradle.properties` の `android.aapt2FromMavenOverride` に設定する。取得した `aapt2` はAGP 7.4.2・8.5.2で動作した報告があるが、AGP 9は未確認。
- SDK約740MB・Gradleキャッシュ約3.7GBを消費する。クリーンビルドは5〜8分程度。
- NDKのarm64 Linux版は存在しないため、C/C++を含むプロジェクトはPC/CIでビルドする。

上記を満たせない場合は、PC等でビルドしたAPKを `android-app install` で端末へ入れ、`android-instrument` で実行する。

重い作業はPCリモート実行へ切り替える。
