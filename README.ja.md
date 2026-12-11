# AndCode

<p align="center">
  <a href="https://github.com/Demonic1594/and-code/actions/workflows/android.yml"><img src="https://github.com/Demonic1594/and-code/actions/workflows/android.yml/badge.svg" alt="CI" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Demonic1594/and-code" alt="License: MIT" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code"><img src="https://img.shields.io/badge/fork%20of-yuga--hashimoto%2Fand--code-blue" alt="Fork of yuga-hashimoto/and-code" /></a>
  <a href="https://github.com/Demonic1594/and-code/releases/latest"><img src="https://img.shields.io/github/v/release/Demonic1594/and-code?label=AndCode%20LH" alt="Fork release" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code/releases/latest"><img src="https://img.shields.io/github/v/release/yuga-hashimoto/and-code?label=upstream%20release" alt="Upstream release" /></a>
</p>

**Claude Code・OpenAI Codex・OpenCode・Google AntigravityをAndroidのネイティブGUIでローカル実行 — ターミナルもPCも不要です。**

AndCodeはAIコーディングエージェントをスマートフォンで快適に扱うためのネイティブAndroid GUIアプリ（Kotlin / Jetpack Compose）です。PRootによる自動セットアップ済みのオンデバイスLinux環境で実行することも、PC/Mac/Linux上のOpenCodeサーバーへリモート接続して会話途中でハンドオフすることもできます。

[フォークのリリース](https://github.com/Demonic1594/and-code/releases/latest) · [アップストリームのリリース](https://github.com/yuga-hashimoto/and-code/releases/latest) · [フォーク独自の機能](docs/FEATURES.md) · [フォークのメモ](docs/FORK.md)

[English](README.md) | [日本語](README.ja.md) | [简体中文](README.zh-CN.md) | [Español](README.es.md) | [Français](README.fr.md) | [Português (Brasil)](README.pt-BR.md) | [Русский](README.ru.md) | [العربية](README.ar.md) | [বাংলা](README.bn.md)（日本語と英語以外の翻訳はアップストリームのもので、このフォーク独自の機能は含みません）

## このフォークについて

このリポジトリは[yuga-hashimoto/and-code](https://github.com/yuga-hashimoto/and-code)のフォークです。アップストリームの`main`に追従しつつ、独自の機能を追加しています（詳細は[docs/FEATURES.md](docs/FEATURES.md)、英語）。

- **DevTools付きブラウザ** — エージェントが起動したページを開く、作り直したアプリ内ブラウザ。Console・Network・Elements・Storage・Sources・Performanceの各パネル、デスクトップ表示、ページ内検索、ズームに対応
- **コードエディタ** — 約30種類のファイルのシンタックスカラー、キーバー、インラインの検索・置換（正規表現・単語単位）、行へ移動、ステータスバー
- **Gitパネル** — ステージ、コミット、amend、ブランチ、スタッシュ、履歴、差分をフルのソース管理画面で操作
- **ストレージ管理** — 容量の内訳を確認し、キャッシュやインストールの残りを安全に整理。サイズ順のフォルダブラウザ付き
- **使用量ページ** — すべてのチャットのトークン数とコストを、日・モデル・エージェント別に表示
- **変更のレビュー・受信トレイ・巻き戻し** — 回答が変更した内容を行コメント付きでレビュー、承認や完了したチャットを1つのリストで処理、チャットを任意のメッセージ（ファイルも含む）まで巻き戻し
- **アーティファクト** — エージェントが作ったページ・図・文書・画像をプレビュー。デスクトップ表示とズームに対応
- **調整できる承認** — 各呼び出しのリスクを承認カードに表示（承認を求めるすべてのエージェント）。Claude Codeでは、プロジェクト単位やMCPサーバー単位の常に許可ルール、ブロックするコマンド、読み取り・Web・編集の種類ごとの許可、許可・拒否の履歴
- **Claude Codeの制御** — 編集のたびやターン終了前に実行するチェック、Write・Edit・NotebookEditツールをプロジェクト内に限るスイッチ（シェルコマンド・MCPツール・フックは外にも書き込める）、Ultracode、コンテキストウィンドウの内訳
- **動き続けるサーバー** — エージェントが起動した開発サーバーはターン後も動き続け、「プロセス」画面で管理可能。ターミナルで起動したサーバーはリンクで共有可能
- **新しいデザイン** — アプリ全体で統一したデザイン、Material Youの配色、コード用のJetBrains Mono、触覚フィードバック、実行設定シート
- **プライバシーと自動化** — 指紋・顔・画面ロックによるアプリのロック、Taskerなど他のアプリから実行できるスケジュール
- **チャットの使い勝手** — メッセージ内検索、チャット内検索、チャットのピン留めと名前変更、`@`でのファイル指定、返信中に送ったプロンプトの保留（送信動作が「キュー」のとき）、引数付きの保存済みプロンプト、任意のメッセージ時点へのファイル復元、本当の削除とアーカイブ、回答と自分のメッセージの完全なMarkdown表示（入れ子のリスト、タスクの箱、表、脚注）、Markdownで共有、画像の貼り付け、返信できる実行中通知

このフォークのビルドは独自のパッケージID（`com.amatsuhara.andcode`）を持つ**AndCode**としてアップストリーム版と並べてインストールでき、データもローカルランタイムのポートも別なので衝突しません。このリポジトリの[リリース](https://github.com/Demonic1594/and-code/releases/latest)からダウンロードするか、自分で[ビルド](#ビルド)するか、プルリクエストの`build-apk`ラベルまたは**PR APK Build**ワークフローで入手できます。最新のリリース以降にマージされた機能は次のリリースに入ります。ビルドの種類とリリースの作り方は[docs/FORK.md](docs/FORK.md)（英語）にあります。

<div align="center">

<p align="center">
  <img src="screenshots/demo.gif" width="260" alt="AndCode デモ：ナビゲーション、モデル選択、リポジトリチャット、画像生成、スケジュール">
</p>

<details>
<summary><strong>スクリーンショット（15枚）を見る</strong>（チャット、受信トレイ、レビュー、巻き戻し、アーティファクト、ブラウザ、エディタ、Git、使用量、ストレージなど）</summary>
<br>
<table>
  <tr>
    <td align="center"><img src="screenshots/fork-chat.jpg" width="180" alt="バグを修正したエージェントの回答の下に変更カードが表示されたチャット"><br><em>チャットと変更カード</em></td>
    <td align="center"><img src="screenshots/fork-drawer.jpg" width="180" alt="エージェント、プロジェクト、最近のチャット、受信トレイ、アーカイブ、スケジュール、使用量、設定を並べたナビゲーションドロワー"><br><em>ナビゲーションドロワー</em></td>
    <td align="center"><img src="screenshots/fork-inbox.jpg" width="180" alt="承認、実行中のチャット、完了したチャットを表示した受信トレイ"><br><em>受信トレイ</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/fork-review.jpg" width="180" alt="行番号付きの変更にコメントできる差分レビュー"><br><em>変更のレビュー</em></td>
    <td align="center"><img src="screenshots/fork-rewind.jpg" width="180" alt="取り消しバナー付きで以前のメッセージまで巻き戻したチャット"><br><em>巻き戻し</em></td>
    <td align="center"><img src="screenshots/fork-artifacts.jpg" width="180" alt="ローカルサーバー、ページ、図、文書を並べたアーティファクトのシート"><br><em>アーティファクト</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/fork-devtools-console.jpg" width="180" alt="ログ、警告、エラー、JavaScript入力欄を表示したDevToolsのConsoleを持つアプリ内ブラウザ"><br><em>ブラウザ：Console</em></td>
    <td align="center"><img src="screenshots/fork-devtools-network.jpg" width="180" alt="リクエストの状態、サイズ、ウォーターフォールを表示したDevToolsのNetworkパネル"><br><em>ブラウザ：Network</em></td>
    <td align="center"><img src="screenshots/fork-editor.jpg" width="180" alt="Kotlinのシンタックスカラー、行番号、キーバーを備えたコードエディタ"><br><em>コードエディタ</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/fork-git.jpg" width="180" alt="ahead/behind、コミット欄、ステージ済み・未ステージのファイルを表示したソース管理画面"><br><em>Gitパネル</em></td>
    <td align="center"><img src="screenshots/fork-usage.jpg" width="180" alt="合計、日別チャート、トークンの内訳、モデル別・エージェント別の内訳を表示した使用量ページ"><br><em>使用量</em></td>
    <td align="center"><img src="screenshots/fork-storage.jpg" width="180" alt="整理カードと使用量の内訳を表示したストレージ管理"><br><em>ストレージ管理</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/fork-model-picker.jpg" width="180" alt="お気に入りのモデルを検索できるモデル・実行先ピッカー"><br><em>モデル・実行先ピッカー</em></td>
    <td align="center"><img src="screenshots/fork-schedules.jpg" width="180" alt="毎日・毎週実行されるスケジュール済みプロンプト"><br><em>スケジュール</em></td>
    <td align="center"><img src="screenshots/fork-settings.jpg" width="180" alt="アイコンタイル付きのカードでグループ化した設定"><br><em>設定</em></td>
  </tr>
</table>
</details>

<sub>アプリ自身の画面をサンプルデータで描画したもので、現在のUIと一致します。ブラウザ内のページは、この描画では表示されません。</sub>

</div>

> 独立したローカルファーストのMITクライアントです（ご自身のアカウント／APIキーで利用）。OpenCode、Anthropic、Google、OpenAIとは無関係であり、プロンプトやトークンを独自サーバーへ中継しません。詳細は[法的情報・第三者ソフトウェア](#法的情報第三者ソフトウェア)を参照してください。

---

## 目次

- [このフォークについて](#このフォークについて)
- [AndCodeが選ばれる理由](#andcodeが選ばれる理由)
- [対応エージェント](#対応エージェント)
- [主な機能](#主な機能)
- [Antigravity](#antigravity)
- [Codex](#codex)
- [リモートOpenCode](#リモートopencode)
- [画面構成](#画面構成)
- [クイックスタート](#クイックスタート)
- [セキュリティ](#セキュリティ)
- [オンデバイスランタイムの詳細](#オンデバイスランタイムの詳細)
- [ハンドオフ（会話途中での実行先切替）](#ハンドオフ会話途中での実行先切替)
- [OpenCode Desktopとの接続](#opencode-desktopとの接続)
- [ビルド](#ビルド)
- [ドキュメント](#ドキュメント)
- [テスト](#テスト)
- [コントリビューション](#コントリビューション)
- [法的情報・第三者ソフトウェア](#法的情報第三者ソフトウェア)
- [ライセンス](#ライセンス)

## AndCodeが選ばれる理由

| 特徴 | AndCode | Termux / SSH | モバイルエディタ（例: Acode） |
|------|:-------:|:------------:|:-----------------------------:|
| タッチ操作特化のネイティブGUI（承認・差分・PRバッジ） | ✓ | — | — |
| 4つの公式CLI（OpenCode / Claude Code / Codex / Antigravity）を自動導入 | ✓ | 手動 | 手動 |
| 自動リロード対応インラインライブプレビュー＆エージェントブラウザ操作 | ✓ | — | — |
| スマホ ⇄ PC/Mac/Linux 間の会話途中ハンドオフ | ✓ | — | — |
| 組み込みAndroid端末制御MCP（`and-code-android`、オプトイン） | ✓ | — | — |
| cronスケジュール実行・音声／ウェイクワード・ホームウィジェット | ✓ | 手動 | — |

## 対応エージェント

| エージェント | オンデバイス | PCリモート | 状態 |
|-------------|:---------:|:---------:|------|
| [OpenCode](https://github.com/sst/opencode) | ✓ | ✓ | 安定版 |
| [Claude Code](https://github.com/anthropics/claude-code) | ✓ | — | ベータ |
| [Google Antigravity](https://github.com/google-antigravity/antigravity-cli) | ✓ | — | ベータ |
| [OpenAI Codex](https://github.com/openai/codex) | ✓ | — | ベータ |

オンデバイスエージェントはPRoot経由でLinux環境内で実行されます。OpenCode、Claude Code、CodexはAlpine Linuxを使用し、Google AntigravityはAlpineと並んで、公式`agy`バイナリのglibc互換性のためDebian Bookworm rootfsも導入します。

## 主な機能

- **ネイティブAndroid GUI** — コーディングエージェントのためのタッチ操作中心インターフェース。通常利用ではCLIや端末は不要
- **オンデバイスランタイム** — Alpine Linux、Git、bash、curl、ripgrep、コーディングエージェントをPRootで自動セットアップ
- **リポジトリ・ワークスペース** — デバイス上でGitリポジトリを開き、ファイルツリーを閲覧し、シンタックスハイライト付きでファイルを表示
- **端末内ファイル** — 全ファイルアクセスを許可すると、端末内のファイル（`/sdcard`、SDカード、USBドライブ）をフォルダ選択画面から閲覧でき、エージェントからも参照可能。アプリ領域へコピーせず、その場で開きます
- **Gitサポート** — GUIでステータスの閲覧と差分の確認ができます（このフォークでは下記のGitパネルも追加）
- **差分ビューア** — 適用前にコード変更をインラインで確認
- **組み込みターミナル** — オンデバイスランタイム内の対話型シェル（本物のPTY）：出力のストリーミング、標準入力、Ctrl+C、色表示に対応し、元のワークスペースで開きます。ここで起動した開発サーバー（Vite、`python -m http.server` など）はチップとして表示され、アプリ内ブラウザでページを開けます。`vim` などの全画面プログラムはまだ未対応です
- **インラインライブプレビュー** — ローカル開発サーバーやワークスペース内の静的サイトを、会話内のインタラクティブなライブカードとして固定表示できます。ファイル変更で自動リロードされ、フローティングボタンへの最小化や全画面のゲストブラウザへの展開にも対応します
- **エージェントによるブラウザ操作** — **エージェントによるゲストブラウザ操作を許可**をオンにすると、ページ表示やプレビュー、ログイン引き継ぎ（`browser_handoff`）、`/sdcard` からの画像添付（`browser_upload`）をエージェントが実行できます（パスワード欄への入力は拒否、デフォルトはオフ）
- **プルリクエストバッジ** — チャットで作成したPRを入力欄の上に固定表示。差分行数と状態（ドラフト／オープン／コンフリクト／マージ済み／クローズ）が一目でわかり、タップでGitHubを開きます
- **ツール承認** — 危険なツール操作の許可・拒否（このフォークではリスク表示・ルール・履歴を追加、下記参照）
- **セッション管理** — 新規作成、再開、フォーク、名前変更、削除
- **スケジュール実行** — 単発またはcronによる定期実行でプロンプトを自動実行し、実行履歴を確認
- **エージェントによる設定管理** — 組み込みの `and-code-settings` MCPサーバー経由で、テーマ・フォント・モデル選択・音声設定の変更や全エージェントへのMCPサーバー登録をエージェントに依頼できます（セキュリティ関連設定はユーザー操作のみ）
- **Android端末制御MCP（オプトイン）** — 組み込みの `and-code-android` MCPサーバーを有効化すると、AccessibilityによるUI操作、通知読み取り、ワイヤレスADBを使ったオンデバイス開発・QAループをエージェントから実行できます（デフォルトはオフ）
- **全エージェント共通のコードナビゲーションツール** — 組み込みの `and-code-files` MCPサーバーが、端末内のすべてのエージェントに同じ読み取り専用ツールを提供します：ファイルとそのクラス・関数のプロジェクトマップ、ファイルのアウトライン、定義の検索、参照の検索、globと前後行に対応したripgrep検索、名前・サイズ・更新時刻によるファイル検索、変更ファイルの構文チェック（Python、JSON、TOML、XML、シェル、JavaScript、マージコンフリクトマーカー）とインストール済みのリンター・型チェッカー（ruffまたはflake8、shellcheck、ktlint、プロジェクトに設定があればtsc、pyright）の実行、ast-grepによる構文ベース検索、関数を変えると何が壊れるかを示すコールグラフ（深さ別の呼び出し元と各々の確度、実行すべきテスト、未コミットの変更にも対応）、そしてプロジェクト独自のコード（プロジェクト独自のコピー、eslint、mypy）を実行するリンター向けの、読み取り専用ではない `files_lint`。ランタイムには `fd`、universal-ctags、tgrep（ファイル数5,000以上のgitプロジェクトで検索をインデックスで高速化）が入り、ast-grepはフル開発ツールと一緒に導入されます
- **全エージェント共通のコードナビゲーションツール** — 組み込みの `and-code-files` MCPサーバーが、端末内のすべてのエージェントに同じ読み取り専用ツールを提供します：ファイルとそのクラス・関数のプロジェクトマップ、ファイルのアウトライン、定義の検索、参照の検索、globと前後行に対応したripgrep検索、名前・サイズ・更新時刻によるファイル検索、変更ファイルの構文チェック（Python、JSON、TOML、XML、シェル、JavaScript、マージコンフリクトマーカー）、ast-grepによる構文ベース検索、そして関数を変えると何が壊れるかを示すコールグラフ（深さ別の呼び出し元と各々の確度、実行すべきテスト、未コミットの変更にも対応）、さらにプロジェクトのテストコマンド（Gradle、pytest、Jest、Vitest、Go、Cargo）を見つけ、変更ファイルに近いテストだけをバックグラウンドで実行し、失敗したテストをファイルと行番号付きで返すテストランナー。テストランナーだけは他のツールと違い、プロジェクトのコードを実行します。ランタイムには `fd`、universal-ctags、tgrep（ファイル数5,000以上のgitプロジェクトで検索をインデックスで高速化）が入り、ast-grepはフル開発ツールと一緒に導入されます
- **全エージェント共通のコードナビゲーションツール** — 組み込みの `and-code-files` MCPサーバーが、端末内のすべてのエージェントに同じツールを提供します：ファイルとそのクラス・関数のプロジェクトマップ、ファイルのアウトライン、定義の検索、参照の検索、globと前後行に対応したripgrep検索、名前・サイズ・更新時刻によるファイル検索、変更ファイルの構文チェック（Python、JSON、TOML、XML、シェル、JavaScript、マージコンフリクトマーカー）、ast-grepによる構文ベース検索、そして関数を変えると何が壊れるかを示すコールグラフ（深さ別の呼び出し元と各々の確度、実行すべきテスト、未コミットの変更にも対応）、さらにプロジェクトのテストコマンド（Gradle、pytest、Jest、Vitest、Go、Cargo）を見つけ、変更ファイルに近いテストだけをバックグラウンドで実行し、失敗したテストをファイルと行番号付きで返すテストランナー。テストランナーだけは他のツールと違い、プロジェクトのコードを実行します。編集もできます：複数ファイルへの複数の編集を1回で適用（空白やインデントがずれていても一致）、行番号ではなく内容で位置を決めるunified diffの適用、ast-grepによる書き換え、コールグラフに沿ったファイル横断のリネーム。どれも全ファイルを書くか何も書かないかのどちらかで差分を返し、書き換えとリネームはまずプレビューを表示します。ランタイムには `fd` とuniversal-ctagsが入り、ast-grepはフル開発ツールと一緒に導入されます
- **全エージェント共通のコードナビゲーションツール** — 組み込みの `and-code-files` MCPサーバーが、端末内のすべてのエージェントに同じ読み取り専用ツールを提供します：ファイルとそのクラス・関数のプロジェクトマップ、ファイルのアウトライン、定義の検索、参照の検索、globと前後行に対応したripgrep検索、名前・サイズ・更新時刻によるファイル検索、変更ファイルの構文チェック（Python、JSON、TOML、XML、シェル、JavaScript、マージコンフリクトマーカー）、ast-grepによる構文ベース検索、そして関数を変えると何が壊れるかを示すコールグラフ（深さ別の呼び出し元と各々の確度、実行すべきテスト、未コミットの変更にも対応）、さらに関数やクラスを名前で1つだけ読む機能（上のドキュメントコメントと使っているimport付き）と、複数の行範囲を1回で読む機能。ランタイムには `fd`、universal-ctags、tgrep（ファイル数5,000以上のgitプロジェクトで検索をインデックスで高速化）が入り、ast-grepはフル開発ツールと一緒に導入されます
- **全エージェント共通のコードナビゲーションツール** — 組み込みの `and-code-files` MCPサーバーが、端末内のすべてのエージェントに同じ読み取り専用ツールを提供します：ファイルとそのクラス・関数のプロジェクトマップ、ファイルのアウトライン、定義の検索、参照の検索、globと前後行に対応したripgrep検索、名前・サイズ・更新時刻によるファイル検索、変更ファイルの構文チェック（Python、JSON、TOML、XML、シェル、JavaScript、マージコンフリクトマーカー）、ast-grepによる構文ベース検索、そして関数を変えると何が壊れるかを示すコールグラフ（深さ別の呼び出し元と各々の確度、実行すべきテスト、未コミットの変更にも対応）、インターフェースの実装やメソッドのオーバーライドの一覧、ロックファイルや生成ファイルを1行にまとめるコンパクトなgit diff・履歴・blame。ランタイムには `fd`、universal-ctags、tgrep（ファイル数5,000以上のgitプロジェクトで検索をインデックスで高速化）が入り、ast-grepはフル開発ツールと一緒に導入されます
- **全エージェント共通のコードナビゲーションツール** — 組み込みの `and-code-files` MCPサーバーが、端末内のすべてのエージェントに同じ読み取り専用ツールを提供します：ファイルとそのクラス・関数のプロジェクトマップ、ファイルのアウトライン、定義の検索、参照の検索、globと前後行に対応したripgrep検索、名前・サイズ・更新時刻によるファイル検索、変更ファイルの構文チェック（Python、JSON、TOML、XML、シェル、JavaScript、マージコンフリクトマーカー）、ast-grepによる構文ベース検索、そして関数を変えると何が壊れるかを示すコールグラフ（深さ別の呼び出し元と各々の確度、実行すべきテスト、未コミットの変更にも対応）。ランタイムには `fd`、universal-ctags、tgrep（ファイル数5,000以上のgitプロジェクトで検索をインデックスで高速化）が入り、ast-grepはフル開発ツールと一緒に導入されます
- **チェックポイントとワンタップの取り消し** — 組み込みの `and-code-checkpoints` MCPサーバーで、エージェントは危険な変更の前にプロジェクトのファイルを保存し、その後の変更を確認し、全部または一部のファイルを戻せます。プロジェクトのgitには触れず、復元自体も取り消せます。ファイルを変更した最新の返信の下の「元に戻す」矢印で、メッセージを送る前の状態に戻せます
- **全エージェント共通の依存関係・ドキュメント検索** — 組み込みの `and-code-deps` MCPサーバーの `deps_lookup` ツールが、ライブラリの最新バージョン、プロジェクトが使っているバージョンの既知の脆弱性（OSV）、そのバージョンのREADMEのうち質問に答える部分をエージェントに伝えます。バージョンはプロジェクトのロックファイルとマニフェスト（npm、Python、GradleとMaven、Cargo、Go、Ruby、PHP、.NET、Dart）から読み取り、`audit: true` で固定された依存関係をまとめて確認できます
- **動的モデル** — 接続中のエージェントインスタンスからモデル・プロバイダー・エージェントを動的取得
- **リアルタイムストリーミング** — SSEによる回答・実行状況・承認要求のリアルタイム受信
- **構造化タイムライン** — reasoning・ツール実行・コマンド出力を折りたたみ表示
- **チャットをまたいで引き継ぐリポジトリプロファイル** — `files_repo_profile` を1回呼ぶだけで、エージェントはリポジトリでの作業方法を把握できます：言語、構成、指示ファイル、マニフェストとCIが定めるビルド・テスト・リント・実行コマンド、エントリポイント、以前のチャットで保存したメモ（`files_repo_note`）。端末内に保存され、リポジトリが変わったときだけ作り直されます。シンボルの索引も温かいまま保つので、新しいチャットでプロジェクトを調べ直す必要がありません
- **音声＋ウェイクワード** — Android音声認識によるプッシュ・トゥ・トーク＋ウェイクワード検出
- **テキスト読み上げ** — 回答の音声読み上げ
- **デジタルアシスタント** — Androidの既定アシスタントとして登録（ホームジェスチャー／コーナースワイプ）
- **ホーム画面ウィジェット** — アプリを開かずにランチャーから直接プロンプトを送信
- **安全な保存** — 接続情報をAndroid Keystoreで暗号化
- **多言語UI** — 英語、日本語、中国語（簡体字）、ロシア語、スペイン語、フランス語、ポルトガル語（ブラジル）、アラビア語、ベンガル語に対応。設定画面から切替可能

### このフォークで追加した機能

- **ゲストブラウザとDevTools** — Console（JavaScriptの入力欄付き）、Network（ヘッダー、ペイロード、ウォーターフォール、cURLとしてコピー）、Elements（タップで検査、CSSルール、ボックスモデル、属性の編集）、Storage、Sources、Performanceをページの下にドッキング
- **コードエディタ** — 入力に合わせた色付け（約30種類のファイル）、折り返しに追従する行番号、自動インデント、キーボード上のキーバー、インラインの検索・置換、行へ移動、文字サイズ
- **Gitパネル** — 上流とのahead/behind付きブランチ、fetch/pull/push、ステージ済み・未ステージの変更、差分、コミットとamend、履歴、ブランチ、スタッシュ
- **ストレージ管理** — AndCodeの使用量の内訳、プロジェクトや実行中のインストールに触れないワンタップ整理、サイズ順のフォルダブラウザ
- **使用量** — すべてのチャットのトークン数とコスト。日別チャートとモデル別・エージェント別の内訳
- **変更カードとレビュー** — 回答が編集したファイルを確認し、行コメントを1つのメッセージとしてエージェントへ返す
- **受信トレイ** — すべてのエージェントの承認・実行中のチャット・未読のチャットを1つのリストに集約。許可／拒否、停止、返信に対応
- **巻き戻し** — OpenCodeのチャットと、エージェントが変更したファイルを、任意のメッセージの時点に戻す
- **メッセージ時点へのファイル復元** — 自前のチェックポイントを持たないオンデバイスのエージェント（Claude Code・Codex・Antigravity・新APIのOpenCode）では、フォルダ外にアプリが保存するスナップショットから、任意のメッセージの前の状態にプロジェクトのファイルを戻す（依存関係・ビルドのフォルダ、gitignore対象のファイル、入れ子のGitリポジトリはスナップショットされず、そのまま残る）
- **アーティファクト** — エージェントが作ったものの全画面プレビューと、起動したローカルサーバーの一覧
- **動き続けるサーバー** — エージェントが`andcode-run`で起動した開発サーバーはターン後も動き続け、クラッシュすると再起動し、設定→プロセスに一覧表示。ターミナルで起動したサーバーはCloudflareのクイックトンネルでリンク共有可能
- **承認** — 承認ごとのリスク表示（承認を求めるすべてのエージェント）。Claude Codeでは、プロジェクト単位（または1つのMCPサーバーの全ツール）の常に許可ルール、どのモードでも拒否するブロック対象コマンド、読み取り・Web・編集の種類ごとの許可、判断の履歴
- **Claude Codeのチェックとガード** — ファイル編集のたびやターン終了前に実行するコマンド（失敗は修正のためClaude Codeに返される）、Write・Edit・NotebookEditツールをプロジェクト内に限るスイッチ（シェルコマンド・MCPツール・フックは外にも書き込める）、メーターから開くコンテキストウィンドウの内訳、再試行・圧縮・モデルのフォールバックのチャット表示
- **常に最新** — 数秒以上アプリを離れたあと、戻るとすぐに再接続して取りこぼしを取得するため、返信を見るためにセッションを開き直す必要がありません
- **メッセージのMarkdown** — 回答も自分のメッセージもCommonMarkとGitHubの表・タスクリスト・取り消し線・脚注で表示。入れ子のリスト、リストやコードを含む引用、列揃えされた表、参照リンクに対応
- **検索と整理** — すべてのチャットのメッセージ内検索、チャット内検索、ピン留め、名前変更、アーカイブ、本当の削除
- **入力欄** — `@`でプロジェクトのファイルを指定、長いメッセージの全画面編集、送信動作が「キュー」のとき返信中に送ったプロンプトを「今すぐ送信」「編集」「削除」付きで保留
- **保存済みプロンプト** — `$ARGUMENTS`や`$1`、`$2`のプレースホルダーを使える`/name`コマンド
- **実行中の通知** — 現在のステップと**停止**を表示する1つの常駐通知と、通知シェードからの**返信**
- **実行設定シート** — エージェントまたは権限モード、思考レベル、高速モード、システムプロンプトのプリセットを1か所に
- **アプリのロック** — アプリを開くとき（必要ならメッセージ送信のたび）に端末の指紋・顔・画面ロックを要求
- **他のアプリからスケジュールを実行** — 作成したトークンでTaskerなどがスケジュールを実行
- **使用量の見積もり** — プランで無料と報告されたターンを、自動更新される価格表の定価で見積もり
- **GitHubトークンでのサインイン** — OAuthクライアントIDのないビルドでは、パーソナルアクセストークンを使用

## Antigravity

Google Antigravity（`agy`）は同じPRoot環境内でオンデバイス実行されます。OpenCodeやClaude CodeがAlpine Linuxを使用するのに対し、Antigravityは公式CLIバイナリのglibc互換性のためDebian Bookworm rootfsを導入します。

- **OAuthサインイン** — ブラウザURLとワンタイムコードによる認証フロー。認証情報はLinux rootfs内（`~/.gemini`）にのみ保存され、Androidの設定領域には保存されません
- **モデル選択** — サインイン済み`agy`インスタンスから動的取得したモデル一覧（Gemini、Claude、GPT-OSSの各バリアント）
- **権限モード** — 3段階の制御：Plan、Accept Edits、Full Access（`--dangerously-skip-permissions`）
- **MCPサーバー** — `~/.gemini/config/mcp_config.json`を直接読み書きし、公式CLIと同じ設定形式に対応
- **サンドボックス起動** — 明示的な端末サイズを持つPTYベースのプロセス。`AGY_CLI_DISABLE_AUTO_UPDATE=1`によりバージョン更新はアプリ側で制御

## Codex

OpenAIのCodex CLIは、OpenCodeやClaude Codeと同じAlpine/PRootサンドボックス内でオンデバイス実行され、`app-server` JSON-RPCプロトコル経由でアプリと通信します。

- **サインイン** — ChatGPTアカウント（ブラウザ認証）またはOpenAI APIキー。他のプロバイダーと同じサインインダイアログを使用
- **MCPサーバー** — 公式の`codex mcp`サブコマンドで管理するため、アプリが`~/.codex/config.toml`を直接書き換えることはありません
- **画像生成** — 組み込みの`image_gen`ツールで生成した画像はチャット上にインライン表示されます
- **セットアップ** — セットアップガイドまたは設定 → エージェント → Codexからインストール可能。Codexのmuslリンクバイナリは共有Alpine環境内でそのまま動作するため、専用rootfsは不要です

実装の詳細は[docs/CODEX.md](docs/CODEX.md)を参照してください。

## リモートOpenCode

オンデバイスエージェントに加えて、AndCodeは追加機能としてPC/Mac/Linux上のOpenCodeに接続できます：

- **リモート接続** — LANまたはTailscale経由で接続
- **実行先切り替え** — 会話中でもAndroidローカル／PCリモート間をシームレスに切り替え（ハンドオフ）
- **自動検出** — QRコードまたはmDNS（ゼロ設定LAN検出）でPCを検索

## 画面構成

| 画面 | 説明 |
|------|------|
| チャット | ホーム画面兼会話画面 — 最近のセッション、折りたたみ可能なreasoning／ツール、音声入力、モデル切替、承認、ハンドオフ |
| 作業先（Workspaces） | ローカルランタイムのセットアップ、PC接続、作業フォルダ、ファイルブラウザ、コードビューア、組み込みターミナル |
| 受信トレイ | すべてのエージェントであなたの対応待ちのもの：承認、実行中のチャット、未読の完了済みチャット |
| スケジュール | 単発またはcronによる定期実行プロンプトの作成・編集・有効／無効切替・実行履歴の確認 |
| 使用量 | すべてのチャットのトークン数とコストを日・モデル・エージェント別に表示（ドロワー → 使用量） |
| Git | ワークスペースのソース管理：変更、コミット、履歴、ブランチ、スタッシュ（ファイルエクスプローラー上部のバーから） |
| ブラウザ | エージェントが起動したページとDevTools（設定 → ゲストブラウザ、またはアーティファクト内のローカルサーバー） |
| 設定 | エージェント・プロバイダー、GitHub、MCPサーバー、モデル表示設定、音声／TTS、デジタルアシスタント、言語、ストレージ |

## クイックスタート

### オンデバイス実行（PC不要）

1. APKをインストール：このフォークの[リリース](https://github.com/Demonic1594/and-code/releases/latest)、またはアップストリームの[リリース](https://github.com/yuga-hashimoto/and-code/releases/latest)から
2. アプリを開く → **作業先** → **このAndroid端末** → **この端末へセットアップ**
3. ランタイムのダウンロード・インストールを待つ（約2分）
4. コーディングエージェントを選択してチャット開始

### PCリモート実行

1. PCでOpenCodeサーバーを起動:

```bash
OPENCODE_SERVER_PASSWORD='your-strong-password' \
  opencode serve --hostname 0.0.0.0 --port 4096 --mdns
```

2. Android端末にAPKをインストール
3. アプリ → **作業先** → **接続先を追加**
4. PCのIPを入力（または**LANで検索**／**QRで追加**で自動発見）

```text
Name:     Mac mini
URL:      http://192.168.1.10:4096
Username: opencode
Password: your-strong-password
```

> Tailscaleも利用可能: `http://100.x.y.z:4096` または `http://your-mac.tailnet-name.ts.net:4096`

### QRコードでのセットアップ

PCでQRコードを生成:

```bash
npx qrcode "opencode://connect?name=Mac%20mini&url=http%3A%2F%2F192.168.1.10%3A4096&username=opencode&password=your-password&insecure=true"
```

アプリの**作業先** → **QRで追加**からスキャンしてください。

## セキュリティ

- ポート4096をインターネットへ直接公開しないでください
- LANまたはTailscaleでの利用を推奨
- 公開ネットワークではHTTPSリバースプロキシを使用
- 危険操作は自動承認されません
- LAN上の平文HTTPは接続先ごとに明示的許可が必要
- PRootは互換実行環境であり、完全なセキュリティサンドボックスではありません。Full Access／bypass permissionsモードを有効にすると、公式CLIが確認なしにコマンド実行やファイル変更を行えるようになります。有効化前にアプリが警告を表示しますが、重要なファイルは各自バックアップし、信頼できるリポジトリ・プロンプト・MCPサーバーとのみ組み合わせて使用してください
- `opencode://connect`用に生成したQRコードには平文の接続パスワードが含まれます。信頼できる相手から受け取ったQRコードのみをスキャンし、QRコードの共有はパスワードの共有と同等に扱ってください

## オンデバイスランタイムの詳細

セットアップ処理（作業先画面から実行）:

1. APKに同梱されたネイティブPRootランナーを検証
2. 公式CDNからAlpine Linux minirootfsをダウンロード
3. GitHub Releasesからエージェントバイナリをダウンロード
4. 両方のSHA-256チェックサムを検証
5. アプリ専用ディレクトリに展開
6. Alpine内にGit、bash、curl、ripgrep、CA証明書をインストール
7. `127.0.0.1:4097`でエージェントサーバーを起動（このフォークのビルドではアップストリーム版と衝突しないよう`4098`）
8. アプリをローカルランタイムに切り替え

固定バージョン（エージェント自体を変更せずアプリのリリースで更新可能。詳細は[`local-runtime-manifest.json`](app/src/main/assets/local-runtime-manifest.json)を参照）:

- Alpine Linux 3.24.1
- OpenCode 1.19.6
- Google Antigravity CLI 1.5.27（Debian Bookworm rootfs）
- 対応アーキテクチャ: arm64-v8a, x86_64

## ハンドオフ（会話途中での実行先切替）

チャットヘッダーのメニュー → **別の実行先で続ける** — アプリが会話の要約プロンプトを生成し、選択した実行先へ送信することで、続きから再開できます（例：通勤中はオンデバイスで開始し、帰宅後はPCで続きを行う）。

## OpenCode Desktopとの接続

`~/.config/opencode/opencode.json`にサーバー設定を追加:

```json
{
  "server": {
    "port": 4096,
    "hostname": "0.0.0.0",
    "mdns": true
  }
}
```

デスクトップアプリを再起動後、Androidアプリの**LANで検索**から発見できます。

## ビルド

必要環境: JDK 17、Android SDK、Python 3、ネットワーク接続（初回のみ）

```bash
./gradlew detekt spotlessCheck :app:lintGithubDebug :app:testGithubDebugUnitTest :app:assembleGithubDebug :app:assembleGithubRelease
```

出力されるAPK:

```text
app/build/outputs/apk/github/debug/app-github-debug.apk
app/build/outputs/apk/github/release/app-github-release-unsigned.apk
```

端末へのインストール:

```bash
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk
```

## ドキュメント

- [オンデバイスランタイム設計](docs/LOCAL_RUNTIME.md)
- [Antigravityローカルランタイム](docs/ANTIGRAVITY.md)
- [Antigravityエージェント同等機能設計書](docs/superpowers/specs/2026-07-27-antigravity-agent-parity-design.md)
- [Claude Codeローカルランタイム](docs/CLAUDE_CODE.md)
- [Codexローカルランタイム](docs/CODEX.md)
- [CIガイド](docs/CI.md)
- [リリースガイド](docs/RELEASE.md)
- [翻訳ガイド](docs/TRANSLATION.md)
- [デバイス検証マトリクス](docs/device-matrix.md)
- [フォークのメモ（デバッグビルド、アップストリームとの同期）](docs/FORK.md)
- [フォーク独自の機能（英語）](docs/FEATURES.md)
- [フォークのロードマップ（予定している作業の順番、英語）](docs/ROADMAP.md)

## テスト

このプロジェクトはBrowserStackでテストされています。

## コントリビューション

コード、バグ報告、端末の動作確認レポート、翻訳など、どんな貢献も歓迎します！ワークフローの共有や質問は[GitHub Discussions](https://github.com/yuga-hashimoto/and-code/discussions)へどうぞ。セットアップと開発フローは[CONTRIBUTING.md](CONTRIBUTING.md)を、翻訳で協力したい場合は[docs/TRANSLATION.md](docs/TRANSLATION.md)を参照してください。

## 法的情報・第三者ソフトウェア

- **提携関係はありません。** AndCodeは独立したプロジェクトであり、OpenCode、Anthropic、Google、OpenAIと提携しておらず、これらの企業による承認、後援、公式サポートも受けていません。
- **公式CLIは端末内で実行されます。** OpenCode、Claude Code、Google Antigravity、OpenAI Codexは各プロジェクトの公式配布チャネルから取得した無改変のバイナリであり、この端末のPRoot Linux環境内（OpenCodeについては利用者自身のPC/Mac/Linux上）で実行されます。AndCodeはこれらのエージェントロジックをフォーク・改変・再実装していません。
- **アカウントやAPI設定は利用者自身が用意します。** AndCodeはClaude、Antigravity、Codex、OpenCode用モデル、GitHubへのアクセスを販売・提供しません。利用者自身のアカウントまたはプロバイダー設定で認証し、各サービスの最新の利用規約が適用されます。
- **AndCode独自サーバーへプロンプトやトークンを中継しません。** プロンプト、ファイル、OAuthトークンが経由するAndCode独自バックエンドは存在しません。リクエストは端末上のCLI（またはPC上のOpenCodeサーバー）から、利用者が設定したプロバイダーへ直接送信されます。詳細は[docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md)を参照してください。
- **OAuthトークンを他のツールへ転用しません。** Claude Code、Antigravity、Codexは、それぞれの公式CLIが通常行うのと同様に、OAuth認証情報をLinux/Debian rootfs内に保持します。AndCodeはこれをAndroidアプリの設定領域、他エージェントの認証情報保存領域、外部サービスへコピーすることはありません。
- **関連文書：** [PRIVACY.md](PRIVACY.md)、[TERMS.md](TERMS.md)、[THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md)、[TRADEMARKS.md](TRADEMARKS.md)、[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)（同梱ランタイムコンポーネントおよび依存ライブラリのOSSライセンス一覧）。これらはアプリ内の**設定 → 法的情報・プライバシー**からオフラインでも確認できます。

ランタイム生成処理の一部は、MITライセンスのHermes Agent Android実装に含まれる汎用Termuxパッケージ解決・展開処理をコーディングエージェント向けに再設計しています。同梱する第三者コンポーネントとライセンスの一覧は[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)を参照してください。

## ライセンス

このリポジトリの**AndCodeソースコード**は[MITライセンス](LICENSE)です。このライセンスが適用されるのはAndCode自身のKotlin/Androidコードのみであり、AndCodeが導入・起動する第三者CLIやランタイム（Claude Code、Google Antigravity、OpenAI Codex、OpenCode、PRoot、Alpine/Debianパッケージなど）には適用されません。それぞれ独自の配布元ライセンスが適用されます。詳細は[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)および[TRADEMARKS.md](TRADEMARKS.md)を参照してください。
