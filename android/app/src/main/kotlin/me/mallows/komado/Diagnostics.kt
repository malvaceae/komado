package me.mallows.komado

import android.util.Log
import me.mallows.komado.network.HostPermissionException
import me.mallows.komado.network.HostSessionEndedException

// 画面、入力、クリップボードの内容とアドレスを含み得る例外の文言は記録せず、状態の変化と失敗の種類だけを残す。
internal object Diagnostics {
    private const val TAG = "Komado"

    fun event(message: String) {
        Log.i(TAG, message)
    }

    fun failure(message: String, error: Throwable? = null) {
        Log.w(TAG, if (error == null) message else "$message: ${describe(error)}")
    }

    fun describe(error: Throwable): String = generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }
        .take(4).joinToString(" < ") {
            when (it) {
                is HostSessionEndedException -> "${it.javaClass.name}(${it.reason.wireName})"
                is HostPermissionException -> "${it.javaClass.name}(${it.permission.wireName})"
                else -> it.javaClass.name
            }
        }
}
