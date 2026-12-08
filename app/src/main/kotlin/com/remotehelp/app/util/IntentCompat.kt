package com.remotehelp.app.util

import android.content.Intent
import android.os.Build
import android.os.Parcelable

/** getParcelableExtra 的类型安全版本（API 33+ 与旧版兼容）。 */
inline fun <reified T : Parcelable> Intent.getParcelableCompat(name: String): T? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(name, T::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(name)
    }
