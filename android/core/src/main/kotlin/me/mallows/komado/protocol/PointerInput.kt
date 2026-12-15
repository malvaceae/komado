package me.mallows.komado.protocol

// 座標は収録画像の左上を原点とし、縦横の長さをそれぞれ100万として表す。
sealed interface PointerInput : ControlInput {
    val x: Int
    val y: Int

    override fun encode(): ByteArray {
        require(x in 0..1_000_000 && y in 0..1_000_000)
        val xValue = x.toString()
        val yValue = y.toString()
        return when (this) {
            is PointerClick -> when (count) {
                1 -> message("pointer.click", xValue, yValue, button.wireValue)
                2 -> {
                    require(button == PointerClick.Button.LEFT)
                    message("pointer.click", xValue, yValue, button.wireValue, "2")
                }
                else -> throw IllegalArgumentException("Invalid click count")
            }
            is PointerMove -> message("pointer.move", xValue, yValue)
            is PointerDrag -> message("pointer.drag", xValue, yValue, phase.name.lowercase())
            is PointerScroll -> {
                require(horizontal in -120..120 && vertical in -120..120 && (horizontal != 0 || vertical != 0))
                message("pointer.scroll", xValue, yValue, horizontal.toString(), vertical.toString())
            }
        }
    }
}

data class PointerClick(override val sequence: Long, override val captureRevision: Long,
                        override val x: Int, override val y: Int, val button: Button, val count: Int = 1) : PointerInput {
    enum class Button(val wireValue: String) { LEFT("left"), RIGHT("right"), MIDDLE("middle") }
}

data class PointerDrag(override val sequence: Long, override val captureRevision: Long,
                       override val x: Int, override val y: Int, val phase: Phase) : PointerInput {
    enum class Phase { BEGIN, MOVE, END }
}

data class PointerMove(override val sequence: Long, override val captureRevision: Long,
                       override val x: Int, override val y: Int) : PointerInput

data class PointerScroll(override val sequence: Long, override val captureRevision: Long,
                         override val x: Int, override val y: Int, val horizontal: Int, val vertical: Int) : PointerInput
