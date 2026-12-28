# Local Agent

Galaxy S25（Snapdragon 8 Elite / SM8750）で動かす、端末の中だけで動くAIアプリです。
質問、文章づくり、翻訳、相談に答え、頼まれればスマホも操作します。操作では、画面を読み取り、考え、
タップや入力をくり返します（最大15ステップ）。話すか操作するかは、頼まれた内容から自分で選びます。
INTERNET 権限を持たないので、画面の内容は外へ送れません。

## ディレクトリ構成

```
LocalAgent/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
├── gradle/
│   ├── libs.versions.toml
│   └── wrapper/gradle-wrapper.properties
├── .github/
│   ├── workflows/build-apk.yml        APKの組み立て
│   ├── workflows/device-test.yml      仮想端末での動作テスト
│   └── device-test.sh
└── app/
    ├── build.gradle.kts
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── java/com/example/localagent/
        │   │   ├── AgentApplication.kt            全体で1つのルーターとループ、NPUライブラリの場所の設定
        │   │   ├── HybridLlmRouter.kt             AICore と LiteRT-LM（NPU）の使い分け
        │   │   ├── AgentAccessibilityService.kt   画面の読み取り、操作、停止ボタン
        │   │   ├── AgentLoopManager.kt            自律ループ
        │   │   ├── AgentProtocol.kt               画面JSON、指示の解析と検証、指示文
        │   │   ├── ChatManager.kt                 会話、すぐ終わる書き換え、画面の操作を1つの入力欄で受け持つ
        │   │   ├── RequestSorter.kt               頼みごとの見分け。よくある頼みはモデルなしで動く
        │   │   ├── PhoneControl.kt                設定の書き換え、アプリや設定ページを開く
        │   │   ├── AgentSettings.kt               選んだモデルの保存
        │   │   ├── AssistActivity.kt              デジタルアシスタントとしての入り口（画面は持たない）
        │   │   ├── AssistPanel.kt                 今の画面の上に出る入力欄。開閉はOS標準のアニメーション
        │   │   ├── ChatScreen.kt                  会話の画面（Compose）
        │   │   ├── SettingsScreen.kt              設定の画面
        │   │   ├── RichText.kt                    返事の太字、箇条書き、コードの表示
        │   │   ├── Look.kt                        色、文字、しずくの動き、アイコン
        │   │   └── MainActivity.kt
        │   └── res/（文字、色、アイコン、xml/accessibility_service_config.xml）
        ├── test/           JVMで動く単体テスト
        └── androidTest/    仮想端末・実機で動くテスト
```

## 使い始める

1. APKを入れる。止められたら、設定 > セキュリティおよびプライバシー > 自動ブロッカー を一時的に切る（入れたら戻す）。
2. アプリの設定（左上）>「画面の操作」からユーザー補助をオンにする。灰色なら、アプリ情報の右上メニューで「制限付き設定を許可」。
3. モデル（.litertlm）を「ダウンロード」フォルダに置き、設定 >「ファイル」で読み込みを許可する。
4. 入力欄に頼みごとを書いて送る。止めるときは、停止ボタンか音量ボタン。

## できること

| 頼み方の例 | 動き | モデル |
|---|---|---|
| ライトをつけて、明るさを40%に、音量を半分に、マナーモードに、3分のタイマー | その場で書き換え | 不要 |
| 通知を見せて、スクショ撮って、画面をロックして | その場で実行（ユーザー補助が必要） | 不要 |
| Wi-Fiをオフにして（Bluetooth、機内モード、位置情報、NFCも） | 設定ページを開いてスイッチを押す。Androidがアプリから隠しているスイッチは、ページを開いて最後の1回だけ本人に任せる | 不要 |
| LINEを開いて、Bluetoothの設定を開いて | 開く | 不要 |
| Spotifyをインストールして | Playストアで探し、押す前に確認してからインストール | 必要 |
| 〇〇を削除して | 確認画面を開く。最後のOKは自分で押す | 不要 |
| 夕飯のメニューを考えて、この文章を英語にして | 会話で答える | 必要 |

rootなしなので、システムファイル、ほかのアプリの中のデータ、Knoxで守られた設定は書き換えられません。

### デジタルアシスタントとして使う

設定 > アプリ > 標準アプリを選択 > デジタルアシスタントアプリ で「Local Agent」を選ぶと、
呼び出したときに今の画面の上へ入力欄が出ます。質問の答えはそのまま入力欄の上に出て、操作は今の画面から始まります。
ユーザー補助がオフのときは、代わりにアプリ本体が開きます。

### 初期化

アプリの設定のいちばん下の「初期化」で、会話、記録、モデルの選択、読み込んだAIを最初の状態に戻せます。
モデルのファイルと、端末の許可は残ります。

## モデル

| ファイル | 大きさ | 動く場所 | 入手 |
|---|---|---|---|
| `gemma-4-E2B-it_qualcomm_sm8750.litertlm` | 3.02 GB | NPU | `litert-community/gemma-4-E2B-it-litert-lm` の過去の版（9262660）。今の一覧からは外れている |
| `gemma-4-E2B-it.litertlm` | 2.59 GB | GPU / CPU | 同じ場所の今の一覧 |
| `Gemma3-1B-IT_q4_ekv1280_sm8750.litertlm` | 689 MB | NPU | `litert-community/Gemma3-1B-IT`。ログインと利用条件への同意が必要 |

名前に `sm8750` を含むモデルをNPUで、含まない汎用モデルをGPU、だめならCPUで読み込みます。

## 知っておくこと

- **AICoreは、このアプリが最前面にある間しか使えません**（ML Kit GenAI の決まり）。ほかのアプリの操作中は LiteRT-LM が考えます。
  そのため、`.litertlm` モデルがないと、考えながら進める操作は続けられません（上の表で「不要」のものは動きます）。
- Androidは、アプリが「守る」と指定したボタンや文字を、自動操作のアプリには見せません（障がいのある人を助ける道具だけが例外です）。
  Wi-Fiのスイッチのように見えないものは、ページを開いたところで本人に任せます。
- パスワード欄には入力しません。購入、支払い、送金、削除、インストール、許可などのボタンは、押す前に確認を出します。
- 銀行アプリなど、画面の読み取りを禁じているアプリは操作できません。

## 組み立てる

Android Studio で開いてそのままビルドするか、`gradle :app:assembleDebug` を実行します（JDK 17以上、Gradle 9.3.1）。
`app/debug.keystore` があればその鍵で、なければ標準のデバッグ鍵で署名します。
