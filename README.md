# Komado

Android端末からMacの画面を見たり操作したりするためのアプリです。デスクトップ全体を表示するほか、使いたいアプリのウインドウだけを開けます。Macと端末が互いに通信できるネットワークで使います。

## 使い方

1. Macのメニューバーから「Komadoを開く」を選びます。「概要」で画面収録を許可し、「接続を受け付ける」をオンにします。端末からMacを操作するには、アクセシビリティも許可します。
2. Macで「端末を追加」を選びます。Androidで「Macを追加」をタップし、Macに表示されたQRコードを読み取ります。
3. Androidで登録したMacを選びます。アプリの一覧からウインドウを開くか、画面下部の「デスクトップ全体を開く」を選びます。

「表示対象を変更」の「このアプリ全体を表示」で、同じディスプレイにある別のウインドウやダイアログも表示できます。ウインドウ共有で右クリックメニューを操作できないときも、この項目で切り替えます。保存ダイアログでキーが届かないときやMacのメニューバーを使うときは、「アプリ」から「デスクトップ全体を開く」を選びます。

画面をタップするとクリック、長押しすると右クリックになります。ピンチで映像を拡大でき、キーボードから文字やショートカットを送れます。Macで操作スペースのショートカットが有効なら、デスクトップ全体の共有中に「キーボード」からCtrl+←またはCtrl+→で切り替えられます。外付けキーボードの⌘AがAndroidのシステム操作に割り当てられている場合は、共有画面の⌘をタップし、表示されたAをタップします。

## ビルド

Mac版のビルドにはXcode、Android版にはJDKとAndroid SDK Platform 37.0・37.2が必要です。最低対象はmacOS 13とAndroid 8.0 (API 26) です。

```sh
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer ./macos/build-app.sh
open macos/.build/Komado.app
```

```sh
./android/gradlew -p android :app:assembleDebug
```

AndroidのAPKは `android/app/build/outputs/apk/debug/app-debug.apk` に生成されます。Macとの接続とウインドウ操作はAndroidエミュレーターで確認しています。Android実機と別端末間のLAN・VPN接続は未検証です。
