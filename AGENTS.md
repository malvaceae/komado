# 開発エージェント向けの決まり

KomadoはMacをホスト、AndroidまたはiOSの端末をクライアントとして使うアプリです。使い方とビルド方法は[README](README.md)にあります。アプリ名はKomado、アプリIDと名前空間の基点は `me.mallows.komado` です。

## 実装

- MacとiOSの画面はSwiftUI、Androidの画面はJetpack ComposeとMaterial 3で作る。画面収録や入力にはOSの公開APIを使い、対応するOSで利用できることを確かめる。
- すべての画面で各OSの標準的な操作と用語を優先する。同じ操作には一貫した表示と挙動を使い、次に何が起きるか分かるようにして、余分な手順を省く。
- 通信仕様を変えるときは、Mac、Android、iOSの実装、`protocol/schemas/` のスキーマ、`protocol/fixtures/` の共通テストデータを一緒に確認する。
- 依存バージョンを固定し、更新時には両端の互換性を確認する。未配布の旧版との互換処理、将来のためだけの抽象化、テストだけで使う製品向けAPIは追加しない。
- OSやCPUの対応範囲を狭めるときや、利用者の操作を独自に制限するときは、必要な理由と影響を確認する。
- 端末認証、通信の暗号化、入力の検証を行う。認証情報や署名鍵をコミットしない。画面の内容、入力文字列、クリップボードの内容をログに残さない。
- コメントは、OSの挙動や処理順の根拠など、コードから読み取れない理由があるときだけ日本語で簡潔に書く。コードの言い換え、見出し、変更の経緯は書かない。

## 日本語の表記

ドキュメント、画面の文言、コメント、コミットメッセージに適用する。

- 日本語と英数字の間にスペースを入れない。例は「Macで開く」「端末を2台登録する」。
- インラインコードの前後には半角スペースを1つ入れる。行頭・行末と、句読点に接する側には入れない。例は「設定は `Info.plist` に書く」。
- 括弧は半角にし、開き括弧の前と閉じ括弧の後に半角スペースを1つ入れる。行頭・行末と、閉じ括弧の直後に句読点が続く場合は入れない。例は「Android 8.0 (API 26) 以降」。
- 範囲には半角のチルダを使い、その両側に半角スペースを1つ入れる。例は「1 ~ 3秒」。
- コミットメッセージは日本語の1行で変更内容を簡潔に書く。

## 検証

開発環境で変更箇所に合うテストを実行する。Macのテストには `swift test --package-path macos`、Androidの単体テストとlint、iOSのビルドには次のコマンドを使う。

```sh
./android/gradlew -p android :core:test :app:testDebugUnitTest :app:lintDebug :security:lintDebug
xcodegen --spec ios/project.yml
xcodebuild -project ios/Komado.xcodeproj -scheme Komado -destination 'platform=iOS Simulator,name=iPhone 18 Pro' -derivedDataPath ios/.derived test
```

Macの前面を切り替えたりウインドウを操作したりするテストは、利用者の操作を妨げないときに `KOMADO_GUI_TESTS=1 swift test --package-path macos` で実行する。

画面や通信を変えたら、エミュレーターや実機で普段の使い方を通して確かめる。共有や操作の変更では、実際のMacアプリをAndroidから選び、映像が表示され、入力が狙ったウインドウの位置に届くことを確認する。変更に応じて、フルスクリーン、別デスクトップ、Mission Control、端末の回転や映像の拡大も試す。ビルド、エミュレーター、実機で確認できた範囲を区別し、未検証の項目はその理由とともに報告する。
