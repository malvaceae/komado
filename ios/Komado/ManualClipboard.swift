import KomadoProtocol

// 「Macへコピー」「Macからコピー」でMacの応答を受けたときの次の手順。
enum ManualClipboard {
    enum Action { case send, receive }

    enum Step: Equatable {
        case sendText
        case write(String)
        case finish(String)
        case fail(String)
    }

    static let unavailableMessage = "コピーできませんでした。Mac側の共有許可とテキストを確認してください。"
    static let localChangedMessage = "この端末側のコピー内容が変わったため、上書きしませんでした。"

    // 操作を始めてからこの端末でコピーされた内容は、利用者が新しく選んだものなので上書きしない。
    static func step(after action: Action, result: ClipboardResponse.Result, localUnchanged: Bool) -> Step? {
        switch (action, result) {
        case (.send, .ready):
            localUnchanged ? .sendText : .fail(localChangedMessage)
        case (.send, .ok):
            .finish("Macにコピーしました")
        case let (.receive, .text(text)):
            localUnchanged ? .write(text) : .fail(localChangedMessage)
        case (_, .unavailable):
            .fail(unavailableMessage)
        case (_, .concealed):
            .fail("Macでパスワードなどの機密として扱われている内容のため、コピーしませんでした。")
        case (_, .changed):
            .fail("Macで新しくコピーされた内容は上書きしませんでした。")
        case (_, .busy):
            .fail("操作中です。もう一度お試しください。")
        default:
            nil
        }
    }
}
