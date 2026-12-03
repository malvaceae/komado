package me.mallows.komado

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal fun Context.needsLocalNetworkPermission() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

internal fun Context.appSettingsIntent() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    Uri.fromParts("package", packageName, null))

internal fun Throwable.isConnectionFailure() = this is EOFException || this is SocketException ||
    this is SocketTimeoutException || this is UnknownHostException
