package me.mallows.komado.protocol

// 座標は収録画像の左上を原点とし、縦横の長さをそれぞれ100万として表す。
// 修飾キーはキー入力と同じく ⌘ 1、⌥ 2、Control 4、Shift 8 のビットで表し、押していなければ省く。
sealed interface PointerInput : ControlInput {
    val x: Int
    val y: Int

    override fun encode(): ByteArray {
        require(x in 0..1_000_000 && y in 0..1_000_000)
        val xValue = x.toString()
        val yValue = y.toString()
        return when (this) {
            is PointerClick -> {
                require(count == 1 || count == 2 && button == PointerClick.Button.LEFT) { "Invalid click count" }
                require(modifiers in 0..15)
                when {
                    modifiers != 0 -> message("pointer.click", xValue, yValue, button.wireValue, count.toString(), modifiers.toString())
                    count == 2 -> message("pointer.click", xValue, yValue, button.wireValue, "2")
                    else -> message("pointer.click", xValue, yValue, button.wireValue)
                }
            }
            is PointerMove -> message("pointer.move", xValue, yValue)
            is PointerDrag -> {
                require(modifiers in 0..15)
                if (modifiers == 0) message("pointer.drag", xValue, yValue, phase.name.lowercase())
                else message("pointer.drag", xValue, yValue, phase.name.lowercase(), modifiers.toString())
            }
            is PointerScroll -> {
                require(horizontal in -120..120 && vertical in -120..120 && (horizontal != 0 || vertical != 0))
                message("pointer.scroll", xValue, yValue, horizontal.toString(), vertical.toString())
            }
        }
    }
}

data class PointerClick(override val sequence: Long, override val captureRevision: Long,
                        override val x: Int, override val y: Int, val button: Button, val count: Int = 1,
                        val modifiers: Int = 0) : PointerInput {
    enum class Button(val wireValue: String) { LEFT("left"), RIGHT("right"), MIDDLE("middle") }
}

data class PointerDrag(override val sequence: Long, override val captureRevision: Long,
                       override val x: Int, override val y: Int, val phase: Phase, val modifiers: Int = 0) : PointerInput {
    enum class Phase { BEGIN, MOVE, END }
}

data class PointerMove(override val sequence: Long, override val captureRevision: Long,
                       override val x: Int, override val y: Int) : PointerInput

data class PointerScroll(override val sequence: Long, override val captureRevision: Long,
                         override val x: Int, override val y: Int, val horizontal: Int, val vertical: Int) : PointerInput
