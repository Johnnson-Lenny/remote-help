// remote-help 根工程：Android 客户端（信令服务器在 signaling-server/，独立 Go 模块）。
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
