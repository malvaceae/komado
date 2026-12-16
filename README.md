# Komado

Android端末からMacの画面を見たり操作したりするためのアプリです。デスクトップ全体を表示するほか、使いたいアプリのウインドウだけを開けます。Macと端末が互いに通信できるネットワークで使います。

## 使い方

1. Macのメニューバーから「Komadoを開く」を選びます。「概要」で画面収録を許可し、「接続を受け付ける」をオンにします。端末からMacを操作するには、アクセシビリティも許可します。
2. Macで「端末を追加」を選びます。Androidで「Macを追加」をタップし、Macに表示されたQRコードを読み取ります。
3. Androidで登録したMacを選びます。アプリの一覧からウインドウを開くか、画面下部の「デスクトップ全体を開く」を選びます。

「表示対象を変更」の「このアプリ全体を表示」で、同じディスプレイにある別のウインドウやダイアログも表示できます。ウインドウ共有で右クリックメニューを操作できないときも、この項目で切り替えます。保存ダイアログでキーが届かないときやMacのメニューバーを使うときは、「アプリ」から「デスクトップ全体を開く」を選びます。

画面をタップするとクリック、長押しすると右クリックになります。ピンチで映像を拡大でき、キーボードから文字やショートカットを送れます。Macで操作スペースのショートカットが有効なら、デスクトップ全体の共有中に「キーボード」からCtrl+←またはCtrl+→で切り替えられます。外付けキーボードの⌘AがAndroidのシステム操作に割り当てられている場合は、共有画面の⌘をタップし、表示されたAをタップします。

## 接続や操作に困ったとき

- 登録結果が分からないときは、Androidで「登録を確認」を選びます。接続できないときは、両端のKomadoを同じバージョンにそろえ、Macの「概要」で接続の受付と権限を確認します。
- 映像が荒い、操作が遅いときは、Androidの「その他」から「接続情報」を開きます。受信映像サイズ、フレームレート、通信の往復時間、パケット損失率を確認できます。Macの「設定」で変更した解像度とフレームレートは、次の共有から反映されます。

## ビルド

対象はmacOS 13以降とAndroid 8.0 (API 26) 以降です。Mac版はXcodeの設定でコマンドラインツールを選択します。Android版にはJDKとAndroid SDK Platform 37.0・37.2が必要です。

```sh
./macos/build-app.sh
open macos/.build/Komado.app
```

Macの開発版は標準でアドホック署名を使うため、更新後に権限の再許可が必要になることがあります。署名用の証明書を用意し、`git config --local komado.developmentIdentity "証明書の名前またはSHA-1ハッシュ"` で指定すると、開発版を毎回同じ証明書で署名できます。

```sh
./android/gradlew -p android :app:assembleDebug
```

Androidのデバッグ用APKは `android/app/build/outputs/apk/debug/app-debug.apk` に生成されます。

### リリースビルド

- `./macos/build-app.sh --dmg` でApple SiliconとIntelに対応した `macos/.build/Komado-release.app` と `macos/.build/Komado.dmg` を作成します。標準はローカル用のアドホック署名です。`--sign` に署名用の証明書名を指定できます。公証は別途必要です。
- `./android/gradlew -p android :app:assembleRelease` でARM64・ARM32・x86_64を含む `android/app/build/outputs/apk/release/app-release-unsigned.apk` を作成します。インストールには署名が必要です。

Android実機と別端末間のLAN・VPN接続は未検証です。
