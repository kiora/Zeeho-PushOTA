# 极核助手 OTA 独立版
安装包名 com.sillage.zeeho.push；Android API 26 起。可与极核助手共存。

## 构建
使用 JDK 17 和 Android SDK Platform 35。

Windows：gradlew.bat clean :app:assembleDebug。

Linux：bash gradlew clean :app:assembleDebug。

产物为 app/build/outputs/apk/debug/app-debug.apk。

基于 极核助手 3.10.14-r49，原原生项目许可证见 licenses/。
