# Komado

AndroidまたはiOSの端末からMacの画面を見たり操作したりするためのアプリです。デスクトップ全体を表示するほか、使いたいアプリのウインドウだけを開けます。Macと端末が互いに通信できるネットワークで使います。

## インストール

Mac版とAndroid版は[Releases](https://github.com/malvaceae/komado/releases)からダウンロードします。iOS版はXcodeからインストールします。Macと端末のバージョンをそろえてください。

### Mac

1. `komado-v<バージョン>.dmg` をダウンロードします。
2. `.dmg` を開いて `Komado.app` をApplicationsへドラッグします。
3. `Komado.app` を開きます。

アプリはDeveloper IDで署名・公証していないため、初回はmacOSに止められます。

- macOS 15以降: 一度開こうとしてから、システム設定の「プライバシーとセキュリティ」を開いて「このまま開く」を押します。
- macOS 13・14: Finderで `Komado.app` を右クリックし、「開く」を選びます。

### Android

`komado-v<バージョン>.apk` を端末にダウンロードして開きます。提供元不明のアプリのインストールを求められたら、ダウンロードに使ったアプリに許可します。前のバージョンを入れている場合は、そのまま上書きでアップデートできます。

### iOS

対象はiOS 17以降です。iPhone Duoの折り目に合わせて表示を切り替えるには、Xcode 27.1以降でビルドします。リポジトリのルートで `xcodegen --spec ios/project.yml` を実行し、生成された `ios/Komado.xcodeproj` をXcodeで開きます。Komadoターゲットの署名用チームを設定し、接続したiPhoneまたはiPadを実行先に選んでビルドして実行します。

## 使い方

1. Macのメニューバーから「Komadoを開く」を選びます。ツールバーのスイッチで接続の受付をオンにし、案内に従って画面収録を許可します。端末からMacを操作するには、アクセシビリティも許可します。
2. Macで「端末を追加」を選びます。端末で「Macを追加」をタップし、Macに表示されたQRコードを読み取ります。「写真から読み取る」でQRコードを写した写真も選べます。
3. 端末で登録したMacを選びます。一覧の「アプリ」からウインドウを開くか、「画面」からディスプレイを選びます。共有中は「アプリ」で一覧に戻ります。一覧のウインドウを長押しすると操作メニューが開きます。

一覧のウインドウの︙から「すべてのウインドウを表示」を選ぶと、そのアプリの別のウインドウやダイアログも表示できます。ウインドウ共有で右クリックメニューを操作できないときも、この項目で切り替えます。保存ダイアログでキーが届かないときやMacのメニューバーを使うときは、「画面」からディスプレイを選びます。

画面をタップするとクリック、長押しすると右クリックになります。ピンチで拡大できます。画面からはみ出した部分やキーボードで隠れた部分を見るには、1本指で映像を動かします。トラックパッドモードではポインタを映像の端に動かします。

iPhone Duoでは、共有中に「その他」から「全画面表示」を選ぶと、端末を開閉しても全画面のまま使えます。途中まで折ると、片側に映像、もう片側にトラックパッドが表示されます。全画面の操作バーで斜めの矢印をタップすると、映像を折り目の両側に広げられます。分割アイコンをタップするとトラックパッドが戻ります。

クリップボードの自動同期はMacで端末を選び、「共有の許可」でクリップボードの共有と自動同期をオンにしてから、端末の「その他」でオンにします。許可は端末ごとに保存され、未接続のときも変えられます。自動再接続したときは復帰後にコピーしたテキストから同期します。

⌘やCtrlなどの修飾キーをタップすると、端末のキーボードが開きます。英数字を入力するとMacにショートカットを送れます。変換候補が出る場合は1文字ずつ確定します。修飾キーはもう一度タップするか、キーボードを閉じると解除されます。

Macで操作スペースのショートカットが有効なら、デスクトップ全体の共有中にCtrl+←またはCtrl+→で切り替えられます。

## 接続や操作に困ったとき

- 登録結果が分からないときは、端末で「登録を確認」を選びます。接続できないときは、両端のKomadoを同じバージョンにそろえ、Macのツールバーで接続の受付を、Komadoの設定の「権限」で画面収録とアクセシビリティを確認します。
- 映像が荒い、操作が遅いときは、端末の「その他」から「接続情報」を開きます。受信映像サイズ、フレームレート、通信の往復時間、パケット損失率を確認できます。Macの「設定」で変更した解像度とフレームレートは、次の共有から反映されます。
- 原因を調べるときは、両端の診断ログを確認します。Macでは `log show --last 1h --predicate 'subsystem == "me.mallows.komado"'`、Androidでは `adb logcat -s Komado`、iOSではConsoleでsubsystem `me.mallows.komado` を表示できます。ログには状態の変化と失敗の種類だけを記録し、画面、入力、クリップボードの内容は記録しません。

## ビルド

対象はmacOS 13以降、Android 8.0 (API 26) 以降、iOS 17以降です。Mac版はXcodeの設定でコマンドラインツールを選択します。Android版にはJDKとAndroid SDK Platform 37.0・37.2が必要です。iOS版にはXcodeと `xcodegen` が必要です。

```sh
./macos/build-app.sh
open macos/.build/Komado.app
```

Macの開発版は標準でアドホック署名を使うため、更新後に権限の再許可が必要になることがあります。署名用の証明書を用意し、`git config --local komado.developmentIdentity "証明書の名前またはSHA-1ハッシュ"` で指定すると、開発版を毎回同じ証明書で署名できます。

```sh
./android/gradlew -p android :app:assembleDebug
```

Androidのデバッグ用APKは `android/app/build/outputs/apk/debug/app-debug.apk` に生成されます。

```sh
xcodegen --spec ios/project.yml
xcodebuild -project ios/Komado.xcodeproj -scheme Komado -destination 'platform=iOS Simulator,name=iPhone 18 Pro' -derivedDataPath ios/.derived build
```

mainへのpushとプルリクエストでは、GitHub Actions (`.github/workflows/check.yml`) がMacのテスト、Androidの単体テスト、lint、計測テストのビルド、iOSのビルドと単体テストを実行します。

### リリースビルド

```sh
./scripts/build-release.sh
```

`build/release` に配布用の `komado-v<バージョン>.dmg` と `komado-v<バージョン>.apk` を作成し、SHA-256を表示します。MacとAndroidのバージョンが一致しないとき、追跡中のファイルに未コミットの変更があるとき、Androidの署名の設定がないときは止まります。バージョンを上げるときは、`macos/app/Info.plist` の `CFBundleShortVersionString` と `android/app/build.gradle.kts` の `versionName` をそろえ、`versionCode` を1つ増やします。引数は `macos/build-app.sh` に渡します。

- Mac版はApple SiliconとIntelに対応し、`komado.developmentIdentity` の証明書で署名します。同じ証明書で署名し続けると、更新後も画面収録とアクセシビリティの許可が引き継がれます。`--sign` で別の証明書を指定できます。Developer IDで署名するときは `--notarize` に `xcrun notarytool store-credentials` で保存したプロファイル名を指定すると、公証してディスクイメージとアプリに記録を付けます。ビルド番号は既定でコミット数になり、`--build-number` で指定できます。
- Android版はARM64・ARM32・x86_64を含み、R8で縮小します。Google Play向けには `./android/gradlew -p android :app:bundleRelease` で `android/app/build/outputs/bundle/release/app-release.aab` を作成します。
- Androidのリリース版に署名するには、`~/.gradle/gradle.properties` に鍵の場所とパスワードを書きます。この設定はリポジトリに入れません。書かれていない場合、リリース版は署名せずにビルドします。同じ鍵で署名しないと上書きでアップデートできないため、鍵は失わないように保管します。

```
komado.release.storeFile=/path/to/komado-release.jks
komado.release.keyAlias=komado
komado.release.storePassword=...
```
- Androidの依存は `android/gradle/verification-metadata.xml` のSHA-256で検証します。依存を更新したら、`./android/gradlew -p android --write-verification-metadata sha256 --rerun-tasks :core:test :app:testDebugUnitTest :app:lintDebug :security:lintDebug :app:assembleDebugAndroidTest :app:bundleRelease :app:assembleRelease` で更新し、差分を確認します。

Android実機と別端末間のLAN・VPN接続は未検証です。
