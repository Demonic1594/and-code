<div align="center">

<img src="fastlane/metadata/android/en-US/images/icon.png" width="96" alt="AndCodeのアプリアイコン">

# AndCode

**Androidスマートフォンで使えるAIコーディングエージェント。**

「Claude Code」、「OpenAI Codex」、「OpenCode」、そして「Google Antigravity」を、ネイティブのタッチ操作優先アプリを通じて、スマートフォン本体で実行できます。パソコンやターミナルアプリは必要ありません。

<p>
  <a href="https://github.com/Demonic1594/and-code/releases/latest"><img src="https://img.shields.io/github/v/release/Demonic1594/and-code?label=release" alt="Latest release" /></a>
  <a href="https://github.com/Demonic1594/and-code/actions/workflows/android.yml"><img src="https://github.com/Demonic1594/and-code/actions/workflows/android.yml/badge.svg" alt="CI" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&amp;logoColor=white" alt="Android 8.0 以降" />
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Demonic1594/and-code" alt="License: MIT" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code"><img src="https://img.shields.io/badge/fork%20of-yuga--hashimoto%2Fand--code-blue" alt="Fork of yuga-hashimoto/and-code" /></a>
  <a href="https://snyk.io/test/github/Demonic1594/and-code"><img src="https://snyk.io/test/github/Demonic1594/and-code/badge.svg" alt="Known vulnerabilities" /></a>
</p>

[**ダウンロード**](https://github.com/Demonic1594/and-code/releases/latest) ·
[特長](#特長) ·
[はじめに](#はじめに) ·
[ドキュメント](#ドキュメント) ·
[問題を報告する](https://github.com/Demonic1594/and-code/issues)

[English](README.md) | [日本語](README.ja.md) | [简体中文](README.zh-CN.md) | [Español](README.es.md) | [Français](README.fr.md) | [Português (Brasil)](README.pt-BR.md) | [Русский](README.ru.md) | [العربية](README.ar.md) | [বাংলা](README.bn.md) | [فارسی](README.fa.md) | [Türkçe](README.tr.md)

<sub>日本語以外の翻訳はアップストリームからのものであり、このフォークで追加された内容は含まれていません。</sub>

<br>

<table>
  <tr>
    <td align="center"><img src="screenshots/fork-chat.jpg" width="170" alt="バグを修正したエージェントの回答の下に変更カードが表示されたチャット"><br><sub>チャット</sub></td>
    <td align="center"><img src="screenshots/fork-review.jpg" width="170" alt="行番号付きの変更にコメントできる差分レビュー"><br><sub>変更内容を確認する</sub></td>
    <td align="center"><img src="screenshots/fork-devtools-console.jpg" width="170" alt="ログ、警告、エラー、JavaScript入力欄を表示したDevToolsのConsoleを持つアプリ内ブラウザ"><br><sub>ブラウザと開発者ツール</sub></td>
    <td align="center"><img src="screenshots/fork-git.jpg" width="170" alt="ahead/behind、コミット欄、ステージ済み・未ステージのファイルを表示したソース管理画面"><br><sub>Git</sub></td>
  </tr>
</table>

</div>

> [!NOTE]
> AndCodeは、独立した「ローカルファースト」型のMITクライアントです。ユーザーは自身のアカウントまたはAPIキーを使用し、AndCodeのサーバーがプロンプト、ファイル、トークンを中継することはありません。Anthropic、OpenAI、Google、OpenCodeとは一切関係がありません。詳細は[法務関連およびサードパーティ製ソフトウェア](#法務関連およびサードパーティ製ソフトウェア)をご覧ください。

## 目次

- [概要](#概要)
- [対応エージェント](#対応エージェント)
- [特長](#特長)
- [スクリーンショット](#スクリーンショット)
- [はじめに](#はじめに)
- [各エージェントに関する注記](#各エージェントに関する注記)
- [デバイス上のランタイムの仕組み](#デバイス上のランタイムの仕組み)
- [セキュリティとプライバシー](#セキュリティとプライバシー)
- [ソースコードからのビルド](#ソースコードからのビルド)
- [ドキュメント](#ドキュメント)
- [このフォークについて](#このフォークについて)
- [AndCodeへの貢献](#andcodeへの貢献)
- [法務関連およびサードパーティ製ソフトウェア](#法務関連およびサードパーティ製ソフトウェア)
- [ライセンス](#ライセンス)

## 概要

AndCodeは、AndroidスマートフォンをAIコーディングエージェントのための本格的なワークステーションに変えます。このアプリは、デバイス上に小型のLinux環境（PRoot経由で動作するAlpine Linuxに加え、Antigravity用のDebian）をインストールし、各リリースチャネルから公式のエージェントCLIをダウンロードして、タッチ操作向けに構築されたネイティブなKotlinおよびJetpack Composeインターフェースでそれらを包み込みます。その機能には、チャット、承認、差分表示、ファイル操作、Git、エージェントが構築したページを表示するブラウザ、そしてエージェントがスマートフォン上で円滑に動作するためのツール一式が含まれます。

また、ローカルネットワークやTailscaleを介して、お使いのコンピュータ上で動作しているOpenCodeに接続し、スマートフォンとコンピュータの間で会話を切り替えることもできます。

|  | AndCode | Termux / SSH | モバイル用コードエディタ（例：Acode） |
|---|:---:|:---:|:---:|
| タッチ操作を重視したエージェントインターフェース（承認、差分表示、PRバッジ） | ✓ | — | — |
| 4つの公式エージェントCLIのワンタップ設定 | ✓ | 手動設定 | 手動設定 |
| ライブプレビューカードとエージェント駆動型ブラウザ | ✓ | — | — |
| スマートフォンとパソコン間で会話を移動する | ✓ | — | — |
| エージェント向けの組み込みツール（コードナビゲーション、テスト、ブラウザ、チェックポイント） | ✓ | — | — |
| エージェントによる定時プロンプト、音声入力、ウェイクワード、ホーム画面ウィジェット | ✓ | 手動設定 | — |

## 対応エージェント

| エージェント | スマートフォンで | パソコンで | ログイン | ステータス |
|-------|:------------:|:-------------:|---------|--------|
| [OpenCode](https://github.com/sst/opencode) | ✓ | ✓ | プロバイダーとAPIキー、OllamaまたはLM Studioを介したローカルモデル | 安定 |
| [Claude Code](https://github.com/anthropics/claude-code) | ✓ | — | Claudeアカウント（ブラウザでのサインイン） | ベータ版 |
| [OpenAI Codex](https://github.com/openai/codex) | ✓ | — | ChatGPTアカウントまたはOpenAI APIキー | ベータ版 |
| [Google Antigravity](https://github.com/google-antigravity/antigravity-cli) | ✓ | — | Google アカウント（ブラウザでのログイン） | ベータ版 |

各エージェントは、公式の、改変されていないCLIです。OpenCode、Claude Code、CodexはAlpine環境を共有しています。一方、Antigravityは、そのバイナリがglibcを必要とするため、これらとは別にDebian環境で動作します。

## 特長

AndCodeの機能の概要をご紹介します。[docs/FEATURES.md](docs/FEATURES.md) には、このフォークの各機能について、その場所や具体的な動作など、詳細が記載されています。

### チャット

- **リアルタイムで構造化された返信。** 折りたたみ可能な推論、ツール呼び出し、コマンド出力を含む回答が次々と表示されます。長いチャットは最新のターンから開き、スクロールするにつれて過去のターンが読み込まれます。
- **ターン実行中のメッセージ。** 実行中のターンに新しいメッセージ（Claude Code、Codex、新しいプロトコル上のOpenCode）で指示を追加したり、「**今すぐ送信**」、「**編集**」、「**削除**」を使ってターンが終了するまでプロンプトを保留にしたり、ターンを中断しない`/btw`でサイドクエスチョンを投げかけたりすることができます（Claude Code、Codex、この端末上のOpenCode）。
- **ツールを共有。** Linux環境に`uv`と`uvx`が導入され、その中のエージェントが1つのパッケージキャッシュを共有します。恒久的に導入したツールは全エージェントのPATHに乗り、エージェントは`/tmp`に専用の仮想環境を作る代わりに`uvx`で1回限りの実行を行います。
- **返信に対して操作を行う。** 各回答の下にあるアクション行から、コピー、再送信、読み上げ、共有、引用、詳細表示を行うことができます。テキスト選択ツールバーからも同じ操作が可能です。メッセージを編集して再送信したり、そのメッセージとそれ以降のすべてを削除したりすることもできます。
- **プロンプトをより素早く作成。** `@` を使ってプロジェクトファイルをメンションしたり、引数付きで `/commands` として保存したプロンプト（端末内またはプロジェクト内のファイルとして保存）、フルスクリーンエディタ、音声入力、画像やファイルの貼り付け・選択、そしてタスクとして登録できる GitHub イシューのリンクなどが利用可能です。
- **完全なMarkdown対応。** 回答や自身のメッセージでは、表、タスクリスト、脚注、ネストされたリスト、コードブロックが表示され、コピーボタンも利用できます。
- **整理して検索。** チャットの名前の変更、ピン留め、アーカイブ、完全削除が可能で、プロジェクトごとにグループ化して表示したり、すべてのチャットのメッセージを検索したり、個々のチャット内のテキストを検索したりできます。
- **チャット全体を共有する。** チャットをMarkdown形式で共有またはコピーしたり、エージェントに自身のチャット履歴を読ませたり、メッセージに添付したりできます。チャットの内容を変更することなく、共有される内容を編集することができます。
- **すべての実行設定を1つのシートにまとめました。** モデルと実行場所を選択するピッカーに加え、お気に入り、チャットごとに保持されモデルごとにも記憶される思考レベル、権限モード、高速モード、Ultracode、システムプロンプトのプリセットなどが用意されています。
- **受信箱。** すべてのエージェントからの承認依頼、進行中のチャット、未読の返信が1つのリストにまとめられ、「許可」、「拒否」、「停止」、「返信」の各機能が利用できます。

### 確認、取り消し、承認

- **変更点を確認しましょう。** エージェントの回答でファイルが編集されると、その下に「変更」カードが表示されます。これをタップすると、変更点の詳細を確認できます。各行に記入したコメントは、1つのメッセージとしてエージェントに送信されます。
- **安全に元に戻す。** 1回タップするだけで、最新の返信によるファイルの変更を元に戻すことができます。ファイルは、メッセージを送信する前の状態に戻すことができ、パソコンでのOpenCodeとのチャットは巻き戻すことができ、エージェントは自身のチェックポイントを保存・復元することができます。これらすべて、プロジェクトのGit履歴には一切影響を与えません。
- **調整可能な承認設定。** すべての承認には、その呼び出しのリスクが表示されます。Claude Codeでは、プロジェクトごとまたはMCPサーバーごとの「常に許可」ルール、ブロックされたコマンド、種類ごとの読み取り・Webアクセス・編集の許可、決定履歴、ファイルの編集をプロジェクト内に限定するスイッチ、および各編集後または完了前に実行されるチェック機能が利用可能です。
- **ワークスペース外のパス。** AndCodeの組み込みツールが`/workspace`外のパスにアクセスできるのは、ユーザーが呼び出しを許可した場合、またはユーザーが設定した許可・拒否ルールに基づいて許可された場合のみです。
- **コンテキストを把握する。** コンテキストウィンドウ（Claude Code、Codex）に何が表示されているかを確認し、「**今すぐ圧縮**」（Codex）で圧縮を行い、チャット内で再試行、圧縮、モデルのフォールバックを確認します。

### コードとプロジェクト

- **ワークスペース。** 端末内のフォルダを開くほか、すべてのファイルへのアクセス権があれば、SDカードやUSBドライブを含め、端末のストレージ上のどこからでもフォルダを開くことができます。
- **コードエディタ。** 約30種類のファイル形式に対応したシンタックスハイライト、キーボード上部のキーバー、正規表現による検索・置換、行移動機能、ステータスバーを備えています。
- **Git パネル。** ステージ、破棄、コミット（Claude Code がメッセージを自動生成可能）、修正、プル、プッシュ、ブランチ、スタッシュ、履歴、差分表示。
- **GitHubアカウント。** パーソナルアクセストークンを使用して連携するか、GitHub OAuthアプリを含むビルドではワンタップで連携できます（[docs/FORK.md](docs/FORK.md)）。これにより、git、プルリクエスト、イシューへのリンク、およびエージェントによるプルリクエストのウォッチ機能が利用可能になります。
- **ターミナル。** デバイス上の環境にある対話型シェル。ここで起動されたサーバーは、ブラウザ上で開くチップとして表示され、Cloudflareのクイックトンネルを介してリンクで共有することができます。
- **チャットごとのワークツリー。** チャットごとに独自のGitワークツリーで開始するため、デバイス上でもリモートのOpenCodeサーバー上でも、1つのプロジェクトに対して複数のチャットが同時に作業を行うことができます。
- **ツールパネル。** ブランチや進捗状況（先行／遅れ）、未コミットの変更、稼働中のサーバーやプロセス、開いているチャットのコンテキスト使用状況とコストを、1つのサイドパネルにまとめて表示します。
- **常に稼働し続けるサーバー。** エージェントが起動する開発用サーバーは、ターン終了後も稼働し続け、クラッシュ後も再起動し、「**プロセス**」画面から管理されます。
- **プルリクエストのバッジ。** チャット内で作成されたプルリクエストは、そのステータスと差分サイズとともに、メッセージボックスの上部に表示されます。

### ブラウザとプレビュー

- **DevTools 搭載のゲストブラウザ。** JavaScript プロンプト付きのコンソール、ヘッダー、ペイロード、ウォーターフォール表示を備えたネットワークタブ、タップで検査できる要素タブ、ストレージ、ソース、パフォーマンスに加え、デスクトップモード、ページ内検索、ズーム機能も搭載しています。
- **インラインのライブプレビュー。** ローカルの開発サーバーをチャット内に「ライブカード」として固定表示でき、ファイルが変更されるたびに自動的に再読み込みされます。
- **アーティファクト。** エージェントが作成したページ、図面、文書、画像を、エージェントが起動したローカルサーバーの横にあるフルスクリーンプレビューで開きます。
- **エージェントはブラウザを操作できます。** エージェントは、画面に表示されるブラウザ、あるいは画面に表示されない非表示のブラウザでページを開き、読み取り、クリック、入力、フォームへの入力を行い、リクエストや要素を検査します。1回の呼び出しでページのエラーをチェックします。ログインが必要な場合はページをユーザーに引き継ぎますが、パスワード入力欄は常に拒否されます。

### すべてのエージェント向けの組み込みツール

デバイス上で実行されるすべてのエージェントには、同じ11個の組み込みMCPサーバーが割り当てられ、それぞれ`and-code-<name>`という名前が付けられています。Claude Codeは、最も頻繁に使用されるツールを最初から読み込み、読み取り専用ツールを使用する際には事前の確認を行いません。

| サーバー | エージェントがそこから得られるもの |
|--------|----------------------|
| `files` | プロジェクトマップ、アウトライン、定義や参照の検索、高速なインデックス検索、コールグラフと影響分析、ターゲットを絞った読み込み、コンパクトなGit diff、履歴とblame、構文チェックとリンター、失敗のみを返すテストランナー、複数ファイルの編集、パッチ、構造的な書き換えや名前の変更、そしてチャット間で引き継がれるリポジトリプロファイル。言語サーバーはオプションの追加機能です。 |
| `run` | レディネスチェックとログを備えた長時間実行プロセス、チャットごとに独自のフォルダと変数を保持するシェル、および環境チェック |
| `browser` | 前述のブラウザツール |
| `checkpoints` | プロジェクトのGit履歴に影響を与えることなく、プロジェクトのファイルを保存、比較、復元する |
| `deps` | 依存関係の最新バージョン、既知の脆弱性（OSV）、および使用中のバージョンのREADME |
| `watch` | プルリクエストのチェック、マージ、レビュー、Actionsの実行、URLやファイルの処理が完了するのを待ち、すべてのチェックに合格するまで（マージされることは決してない）、バックグラウンドでプルリクエストの草案の修正を続けます。 |
| `chat` | ターンを終了せずに、ターン途中でメッセージを送信する |
| `sessions` | 他のチャットの一覧表示、閲覧、メッセージ送信（オプトイン方式、チャットごとに承認が必要） |
| `schedule` | スケジュールされたエージェントのプロンプトを作成・変更する（通知が届きます） |
| `settings` | AndCodeの設定を変更し、すべてのエージェントに対してMCPサーバーを登録する |
| `android` | Android デバイスの制御（オプトイン）：UI 自動化、通知、ワイヤレスデバッグ、アプリのインストール、起動、ログ、テスト、パフォーマンス、起動時間、およびデバッグ用アプリデータベース |

### 自動化と通知

- **スケジュールされたプロンプト。** 1回限りの実行や定期的な（cron）実行が可能で、テンプレートや実行履歴も利用できます。Taskerやその他のアプリでは、ユーザーが作成したトークンを使用してスケジュールを開始できます。
- **通知シェードから操作できます。** ライブ通知には、現在進行中のステップと「**停止**」が表示されます。アプリを開かずに、終了したチャットに返信したり、ツールの許可・拒否を行ったり、エージェントの質問に答えたりできます。
- **エージェントによる監視とプルリクエストの自動処理。** エージェントはバックグラウンドでイベントを待機し、イベントが発生したら処理を再開することができます。
- **フローティングToDoカード**（オプトイン）。チャット中のタスクリストを他のアプリの上に表示し続けます。

### スマートフォンとの連携

- **音声機能。** プッシュ・トゥ・トーク、ウェイクワード、返信の読み上げ。
- **スマホの至る所に。** 標準のデジタルアシスタント、ホーム画面のウィジェット、クイック設定タイル、そしてピン留めしたチャットへのアプリショートカット。
- **Androidデバイスの制御**（オプトイン）。エージェントは、アクセシビリティ機能を通じてアプリを自動化し、スマートフォンの通知内容を読み取り、専用のペアリング画面を備えたワイヤレスデバッグ機能を使用します。Android 11以降では、エージェントが開いたアプリは、ユーザーが自分の画面を使い続けながら、非表示のディスプレイ上で実行することができます。

### このアプリ

- **使用量。** すべてのチャットにおけるトークン数とコストを、日別、モデル別、エージェント別に表示します。各ターンあたりのコストがゼロと報告されるプランについては、定価に基づく概算値が表示されます。
- **ストレージマネージャー。** AndCode が使用しているファイルを確認し、プロジェクトに触れることなくワンタップで整理整頓でき、サイズ順に並べ替えたフォルダを閲覧できます。
- **プライバシー。** スマートフォンの指紋認証、顔認証、または画面ロックによるアプリロックに加え、認証情報はAndroid Keystoreに保存されます。
- **各セクションごとの設定**に加え、「**開発者に送信**」をタップした場合にのみ開発者にレポートを送信する診断シート、およびオフラインでも閲覧可能な法的文書、ライセンス、依存関係リストが用意されています。
- **外観と操作感。** Material Youのカラーパレット、コード表示にはJetBrains Monoフォント、ハプティックフィードバック、そして10言語（英語、日本語、簡体字中国語、スペイン語、フランス語、ブラジルポルトガル語、ロシア語、アラビア語、ベンガル語、ペルシャ語）に対応しています。

## スクリーンショット

<details>
<summary><strong>スクリーンショット（15枚）を見る</strong></summary>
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

<sub>アプリ自身の画面をサンプルデータで描画したもので、現在のUIと一致します。ブラウザ内のページは、この描画では表示されません。</sub>
</details>

## はじめに

### 要件

- Android 8.0 (API 26) 以降、64ビット ARM (`arm64-v8a`) または `x86_64` 搭載デバイス
- Linux 環境およびインストールするエージェント用に十分な空きストレージ容量が必要です。オプションの言語サーバーは約 0.8 GB（開発ツールチェーンを除くと 1.4 GB）の容量を必要とし、Antigravity は独自の Debian 環境を追加します。
- セットアップ用のインターネット接続、および使用したいエージェントのアカウントまたはAPIキー

### インストール

1. [最新リリース](https://github.com/Demonic1594/and-code/releases/latest) から `andcode-<tag>.apk`（例：`andcode-v1.2.50.apk`）をダウンロードしてください。同梱の `.sha256` ファイルを使用して、ダウンロード内容の整合性を確認できます。
2. スマートフォンでAPKを開き、Androidから確認のメッセージが表示されたら、そのソースからのインストールを許可してください。

> [!IMPORTANT]
> v1.2.50以降のリリースは、このフォーク独自の鍵で署名されており、`com.amatsuhara.andcode`としてインストールされます。これらは、別のアプリである**AndCode LH**（v1.2.29以前）を更新するものではありません。また、Androidでは、同じパッケージのデバッグビルドがアンインストールされ、そのデータが削除されるまで、その上に上書きインストールすることはできません。詳細は [docs/FORK.md](docs/FORK.md) をご覧ください。

### スマートフォンでエージェントを実行する

1. 「AndCode」を開き、「**Androidでセットアップを開始**」をタップします。
2. AndCodeは、Linux環境とエージェントをダウンロードして確認します（回線状態が良好な場合、約2分かかります）。また、開発ツールチェーン一式を含めることもできます。
3. プロバイダーを接続するか、エージェントにログインしてから、チャットを開始してください。

その他のエージェント、言語サーバー、開発ツールは、後で「**設定**」→「**ローカルランタイム**」から追加できます。

### パソコンからOpenCodeに接続する

1. お使いのコンピュータで OpenCode を起動します：

   ```bash
   OPENCODE_SERVER_PASSWORD='<choose-a-password>' \
     opencode serve --hostname 0.0.0.0 --port 4096 --mdns
   ```

2. AndCodeでは、「**PC・Macへ接続する**」をタップするか、後で「**ワークスペース**」→「**接続先を追加**」をタップしてください。
3. 「**LANで検索**」をタップし、アドレスを手動で入力するか、QRコードをスキャンしてから、パスワードを入力してください。例：

   ```text
   Name:     Mac mini
   URL:      http://192.168.1.10:4096
   Username: opencode
   Password: <the password you chose>
   ```

`http://100.x.y.z:4096` や `http://your-mac.tailnet-name.ts.net:4096` といった、Tailscale のアドレスも同様に機能します。

<details>
<summary>QRコードで接続する</summary>

コンピューターでコードを生成する：

```bash
npx qrcode "opencode://connect?name=Mac%20mini&url=http%3A%2F%2F192.168.1.10%3A4096&username=opencode&password=<your-password>&insecure=true"
```

その後、「**ワークスペース**」→「**QRで追加**」からスキャンしてください。このコードにはパスワードが平文で含まれているため、パスワードそのものと同様に扱ってください。
</details>

<details>
<summary>OpenCodeデスクトップアプリを使用する</summary>

`~/.config/opencode/opencode.json` にサーバー設定を追加し、アプリを再起動してください：

```json
{
  "server": {
    "port": 4096,
    "hostname": "0.0.0.0",
    "mdns": true
  }
}
```

すると、「**LANで検索**」の下に表示されます。
</details>

### スマートフォンとパソコン間で会話を移動する

チャット中に、モデルおよびランタイムピッカーから別のエージェントを選択してください。画面は同じ会話画面のままとなり、次のメッセージにはその会話履歴が引き継がれて選択したエージェントに送信されるため、スマートフォンで会話を始めてデスクで続けたり、その逆の順序で進めたりすることができます。レート制限、リージョンロック、ログイン失敗時のエラーカードでも同様の切り替えが可能で、ドロワーからチャットを再開した際も、引き継がれた会話履歴は保持されます。

## 各エージェントに関する注記

<details>
<summary><strong>Claude Code</strong></summary>

- ブラウザ経由でログインすると、その認証情報はLinux環境内のClaude Code独自のストレージに保存されます。
- AndCodeの承認管理機能を最大限に活用します。プロジェクトごとのルール、ブロックされたコマンド、種類ごとの許可設定、履歴、編集後のチェック、およびファイルの編集をプロジェクト内に限定するスイッチなどが利用可能です。
- Ultracode、コンテキストウィンドウの分解表示、サイドクエスチョン（`/btw`）、ステアリング、およびツールによって返される画像がサポートされています。

[docs/CLAUDE_CODE.md](docs/CLAUDE_CODE.md)を参照してください。
</details>

<details>
<summary><strong>OpenAI Codex</strong></summary>

- 共有のAlpine環境で実行され、`app-server` JSON-RPCプロトコルを介してアプリと通信します。
- ChatGPTアカウント（ブラウザ経由）またはOpenAI APIキーでログインします。
- MCPサーバーは公式の `codex mcp` コマンドで管理されるため、`~/.codex/config.toml` を手動で編集することは一切ありません。
- `image_gen` ツールで生成された画像がチャットに表示されます。また、コンテキストメーター、「**今すぐ圧縮**」、`/btw`、および質問カードもサポートされています。

[docs/CODEX.md](docs/CODEX.md)を参照してください。
</details>

<details>
<summary><strong>Google Antigravity</strong></summary>

- 公式の `agy` バイナリには glibc が必要であるため、Alpine と並行して Debian Bookworm 環境で動作します。
- ワンタイムコードを使用してブラウザからログインします。認証情報はLinux環境（`~/.gemini`）に保存され、Androidの設定には一切保存されません。
- ライブモデルカタログ、3つの権限モード（「プランのみ」、「編集を許可」、「フルアクセス」）、および公式の `~/.gemini/config/mcp_config.json` 形式の MCP サーバー。

[docs/ANTIGRAVITY.md](docs/ANTIGRAVITY.md)を参照してください。
</details>

<details>
<summary><strong>OpenCode</strong></summary>

- スマートフォン上では、Agent Client Protocol（ACP）を介して動作します。AndCodeは必要に応じてこれを起動し、サーバーを常時稼働させることなく直接通信を行います。プロバイダーへのサインインやその他のいくつかの操作を行う際のみ、短時間だけ `opencode serve` が起動されます。チャットの巻き戻しや進行中のターンの操作は、現時点ではACPでは利用できません。サイドクエスチョン（`/btw`）はチャットのフォーク上で回答され、回答後に削除されます。
- コンピュータ上では `opencode serve` として実行され、ローカルネットワークまたはTailscale経由でアクセスできます。
- OpenCodeがサポートするすべてのプロバイダーに対応しており、OllamaおよびLM Studioにはローカルモデル用のプリセットが用意されています。

[docs/LOCAL_RUNTIME.md](docs/LOCAL_RUNTIME.md) および [docs/ACP.md](docs/ACP.md) を参照してください。
</details>

## デバイス上のランタイムの仕組み

セットアップは、初回起動ガイドから、または「**設定**」→「**ローカルランタイム**」から開始します：

1. APKに同梱されているPRootランナーを検証します。
2. Alpine Linuxのミニrootfsとエージェントを公式リポジトリからダウンロードし、それらのSHA-256チェックサムを確認します。
3. それらをアプリのプライベートストレージに抽出します。
4. Alpine内にGit、bash、curl、ripgrep、fd、universal-ctags、およびCA証明書をインストールし、tgrepとuvと構文木のパッケージを追加します。また、選択した場合は、開発用ツールチェーン一式をインストールします。
5. オンデマンドでエージェントを起動し、各エージェントが独自のプロトコルを介してアプリと通信するようにし、アプリをローカルランタイムに切り替えます。

アプリのリリースに合わせて更新されたピン留めバージョン（[`local-runtime-manifest.json`](app/src/main/assets/local-runtime-manifest.json) および [`AntigravityManifest.kt`](app/src/main/java/com/yugahashimoto/andcode/runtime/local/AntigravityManifest.kt) を参照）：

| コンポーネント | バージョン |
|-----------|---------|
| Alpine Linux | 3.24.1 |
| OpenCode | 1.19.6 |
| Google Antigravity CLI | 1.5.27 (Debian Bookworm) |
| アーキテクチャ | arm64-v8a, x86_64 |

PRootは互換性レイヤーであり、セキュリティサンドボックスではありません。エージェントはAndCode独自のAndroidユーザーとして実行され、アプリがアクセスできる範囲にアクセスできます。詳細については、[docs/LOCAL_RUNTIME.md](docs/LOCAL_RUNTIME.md)をご覧ください。

## セキュリティとプライバシー

- AndCodeサーバーは、プロンプト、ファイル、トークンを中継することはありません。リクエストはエージェントから設定したプロバイダーへ直接送信され、各エージェントはLinux環境内で独自のサインイン情報を保持します。
- 接続認証情報は、Android Keystore を使用して暗号化されます。
- このアプリは、リスクを伴う操作を独自に承認することは決してありません。フルアクセスモードでは、エージェントが確認を求めずにコマンドを実行したりファイルを編集したりできますが、このモードを有効にする前にアプリから警告が表示されます。
- エージェントは、信頼できるリポジトリ、プロンプト、およびMCPサーバーにのみ設定し、重要なファイルのバックアップを必ず取っておいてください。
- OpenCodeサーバーのポートをインターネットに公開してはいけません。ローカルネットワークまたはTailscaleを利用し、パブリックネットワーク上ではHTTPSリバースプロキシを使用してください。LAN上でプレーンHTTPを使用する場合は、接続ごとに明示的な同意が必要です。
- 「**開発者に送信**」をタップした場合にのみ、診断データが送信されます。匿名の利用状況分析およびクラッシュレポートは、「**設定**」→「**プライバシー**」で有効にしない限り、無効のままとなります。

脆弱性を報告するには、[SECURITY.md](SECURITY.md)をご覧ください。

## ソースコードからのビルド

必要条件：JDK 17、Android SDK、Python 3、および初回ビルド時のネットワーク接続。

```bash
./gradlew detekt spotlessCheck :app:lintGithubDebug :app:testGithubDebugUnitTest :app:assembleGithubDebug
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk
```

デバッグビルドは `com.amatsuhara.andcode` としてインストールされ、ユーザーのデバッグキーで署名されます。署名済みのリリース版は、**Fork release** ワークフローによってビルドされます。その方法については、[docs/FORK.md](docs/FORK.md) に説明があります。

## ドキュメント

| トピック | 文書 |
|-------|----------|
| フォークの各機能、その場所、および動作について | [docs/FEATURES.md](docs/FEATURES.md) |
| デバイス内ランタイムの設計 | [docs/LOCAL_RUNTIME.md](docs/LOCAL_RUNTIME.md) |
| Claude Code, Codex, Antigravity | [docs/CLAUDE_CODE.md](docs/CLAUDE_CODE.md) · [docs/CODEX.md](docs/CODEX.md) · [docs/ANTIGRAVITY.md](docs/ANTIGRAVITY.md) |
| エージェント・クライアント・プロトコルのサポート | [docs/ACP.md](docs/ACP.md) |
| エージェントが起動するアプリの表示 | [docs/AGENT_DISPLAY.md](docs/AGENT_DISPLAY.md) |
| 認証とデータフロー | [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md) |
| トークンの効率性 | [docs/TOKEN_EFFICIENCY.md](docs/TOKEN_EFFICIENCY.md) |
| Forkに関する注意事項：ビルド、リリース、およびアップストリームとの同期 | [docs/FORK.md](docs/FORK.md) |
| ロードマップ | [docs/ROADMAP.md](docs/ROADMAP.md) |
| CI、リリース、およびデバイスの検証 | [docs/CI.md](docs/CI.md) · [docs/RELEASE.md](docs/RELEASE.md) · [docs/device-matrix.md](docs/device-matrix.md) |
| アプリの翻訳 | [docs/TRANSLATION.md](docs/TRANSLATION.md) |
| 25種類のエージェント型コーディングツールの調査 | [docs/AGENTIC_CODING_LANDSCAPE.md](docs/AGENTIC_CODING_LANDSCAPE.md) |

## このフォークについて

このリポジトリは、[yuga-hashimoto/and-code](https://github.com/yuga-hashimoto/and-code)のフォークです。本リポジトリはアップストリームの `main` ブランチを踏襲しつつ、その上に独自の機能を追加しています。その中には、DevTools 搭載のブラウザ、コードエディタ、Git パネル、レビュー、元に戻す機能とチェックポイント、承認制御、受信箱、使用量およびストレージ画面、そして組み込みエージェントツールの大部分が含まれます。[docs/FEATURES.md](docs/FEATURES.md) にすべての機能が記載されています。

- **別のアプリです。** このフォークは、アップストリーム版のインストールとは別に、独自のデータを持つ **AndCode** (`com.amatsuhara.andcode`) としてインストールされるため、両者が競合することはありません。
- **バージョンはアップストリームに準拠しています。** 通常、各リリースには、そのリリースに含まれるアップストリームリリースのバージョンが採用されます。v1.2.50 のみが例外で、このリリースにはアップストリームの v1.2.53 が含まれています ([docs/FORK.md](docs/FORK.md))。
- **ビルド。** [リリース](https://github.com/Demonic1594/and-code/releases/latest) から署名済みAPKを入手するか、ご自身でビルドするか、または `build-apk` ラベルが付いたプルリクエスト、あるいは **PR APK Build** ワークフローからテストビルドを入手してください。最新リリース以降にマージされた機能は、次のリリースで提供されます。

## AndCodeへの貢献

コード、バグ報告、デバイスの互換性に関する報告、翻訳など、どのような貢献も歓迎します。[このフォークのトラッカー](https://github.com/Demonic1594/and-code/issues)でイシューを作成してください。セットアップやワークフローについては[CONTRIBUTING.md](CONTRIBUTING.md)を、アプリの翻訳に関するヘルプについては[docs/TRANSLATION.md](docs/TRANSLATION.md)をご参照ください。

本プロジェクトはBrowserStackを使用してテストされており、セキュリティスキャンは[Snyk](https://snyk.io/)によって提供されています。

## 法務関連およびサードパーティ製ソフトウェア

- **提携関係はありません。** AndCodeは独立したプロジェクトです。OpenCode、Anthropic、Google、OpenAIとは、提携関係にないほか、これら各社による推奨、後援、公式な支援も受けていません。
- **公式CLI。** OpenCode、Claude Code、Google Antigravity、およびOpenAI Codexは、各プロジェクトの公式かつ改変されていないバイナリであり、公式チャネルからダウンロードされ、お使いのスマートフォン上のLinux環境（OpenCodeの場合はご自身のコンピュータ上）で実行されます。AndCodeは、これらのエージェントロジックをフォークしたり、パッチを適用したり、再実装したりすることはありません。
- **ご自身のアクセス権について。** AndCodeは、Claude、Antigravity、Codex、OpenCodeの各モデルやGitHubへのアクセス権を販売、再販、または提供することはありません。お客様は、ご自身のアカウントまたはプロバイダーの設定を使用して、当該プロバイダーの利用規約に基づきログインすることになります。
- **中継なし。** プロンプト、ファイル、OAuthトークンは、AndCodeサーバーを経由することはありません。詳細は [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md) をご覧ください。
- **個別の認証情報。** Claude Code、Antigravity、Codex は、それぞれの CLI が通常そうであるように、Linux 環境内で独自の OAuth 認証情報を保持しています。AndCode は、これらの認証情報を Android の設定、他のエージェントのストレージ、あるいは外部サービスにコピーすることは決してありません。
- **詳細：** [PRIVACY.md](PRIVACY.md)、[TERMS.md](TERMS.md)、[THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md)、[TRADEMARKS.md](TRADEMARKS.md)、および[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。これらはすべて、「**設定**」→「**法的情報・プライバシー**」からもオフラインで閲覧可能です。

このランタイムは、Termuxの汎用的なパッケージ解決および展開ロジックを再利用しています。このロジックは、コーディングエージェント向けに再設計されたものであり、MITライセンスの下で公開されているHermes AgentのAndroid実装から着想を得ています。

## ライセンス

AndCodeのソースコードは[MITライセンス](LICENSE)の下で提供されています。このライセンスはAndCode自身のコードのみを対象としており、AndCodeがインストールまたは起動するサードパーティ製のCLI、ランタイム、パッケージ（Claude Code、Google Antigravity、OpenAI Codex、OpenCode、PRoot、AlpineおよびDebianパッケージなど）は対象外です。これらについては、それぞれ独自のライセンスが適用されます。詳細は、[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) および [TRADEMARKS.md](TRADEMARKS.md) をご覧ください。
