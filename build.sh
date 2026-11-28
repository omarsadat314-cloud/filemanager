#!/bin/bash
# Generates a complete Android project around the HTML + bridge and builds a debug APK.
set -e
HTML="$(ls *.html | head -1)"
KT="$(ls FileManagerBridge*.kt | head -1)"
P=proj
PKG=app/src/main/java/com/example/filemanager
mkdir -p $P/$PKG $P/app/src/main/assets
cp "$HTML" $P/app/src/main/assets/index.html
cp "$KT" $P/$PKG/FileManagerBridge.kt

cat > $P/settings.gradle <<'EOF'
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "FileManager"
include(":app")
EOF

cat > $P/build.gradle <<'EOF'
plugins {
    id 'com.android.application' version '8.5.2' apply false
    id 'org.jetbrains.kotlin.android' version '1.9.24' apply false
}
EOF

cat > $P/gradle.properties <<'EOF'
org.gradle.jvmargs=-Xmx2g
android.useAndroidX=true
EOF

cat > $P/app/build.gradle <<'EOF'
plugins {
    id 'com.android.application'
    id 'org.jetbrains.kotlin.android'
}
android {
    namespace 'com.example.filemanager'
    compileSdk 34
    defaultConfig {
        applicationId 'com.example.filemanager'
        minSdk 26
        targetSdk 34
        versionCode 1
        versionName '3.8.16'
    }
    compileOptions {
        sourceCompatibility JavaVersion.VERSION_17
        targetCompatibility JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = '17' }
}
EOF

cat > $P/app/src/main/AndroidManifest.xml <<'EOF'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">
    <uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" />
    <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
    <uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />
    <uses-permission android:name="android.permission.PACKAGE_USAGE_STATS" tools:ignore="ProtectedPermissions" />
    <application
        android:label="مدیر فایل"
        android:supportsRtl="true"
        android:requestLegacyExternalStorage="true"
        android:theme="@android:style/Theme.DeviceDefault.NoActionBar">
        <activity android:name=".MainActivity" android:exported="true"
            android:configChanges="orientation|screenSize|keyboardHidden|uiMode">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
EOF

cat > $P/$PKG/MainActivity.kt <<'EOF'
package com.example.filemanager

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.webkit.WebView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var lastBack = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(FileManagerBridge(this, web), "AndroidFM")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        val js = "(function(){var h=view==='home'&&!sel.length&&!document.getElementById('dim').classList.contains('show')&&!document.getElementById('ddim').classList.contains('on')&&!document.getElementById('sdim').classList.contains('on');if(!h)_bk();return h})()"
        web.evaluateJavascript(js) { r ->
            if (r == "true") {
                val now = System.currentTimeMillis()
                if (now - lastBack < 2000) finish()
                else {
                    lastBack = now
                    Toast.makeText(this, "برای خروج دوباره بزنید", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
EOF

yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses > /dev/null 2>&1 || true
cd $P
gradle assembleDebug --no-daemon --stacktrace
cd ..
mkdir -p out
cp $P/app/build/outputs/apk/debug/app-debug.apk out/FileManager.apk
