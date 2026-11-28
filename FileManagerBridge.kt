/*
 * پل بومی اندروید برای «تحلیل حافظه» — داده‌های واقعی همان گوشی را به فایل HTML می‌دهد.
 *
 * ── راه‌اندازی (یک‌بار) ──────────────────────────────────────────────
 * ۱) این فایل را در پروژهٔ Android Studio کنار MainActivity بگذارید و خط package را با نام پکیج خودتان عوض کنید.
 * ۲) در MainActivity بعد از ساخت WebView:
 *        webView.settings.javaScriptEnabled = true
 *        webView.addJavascriptInterface(FileManagerBridge(this, webView), "AndroidFM")
 *        webView.loadUrl("file:///android_asset/FileManager-preview.html")
 * ۳) در AndroidManifest.xml (بیرون از <application>):
 *        <uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" />
 *        <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
 *        <uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />
 *        <uses-permission android:name="android.permission.PACKAGE_USAGE_STATS"
 *            tools:ignore="ProtectedPermissions" />
 *    (و xmlns:tools="http://schemas.android.com/tools" را روی تگ <manifest> اضافه کنید.)
 * ۴) minSdk = 26 یا بالاتر.
 *
 * دو دسترسی در تنظیمات گوشی باید روشن شود (اپ خودش کارت «دسترسی لازم است» را در صفحهٔ تحلیل نشان می‌دهد):
 *   • «دسترسی به همهٔ فایل‌ها»  → شمارش دقیق عکس/ویدیو/موسیقی/اسناد/بایگانی/فایل‌های بزرگ/تکراری
 *   • «دسترسی به آمار مصرف»     → حجم واقعی هر برنامه و حافظهٔ پنهان آن
 * بدون این دو، فقط حافظهٔ کل و آزاد (دقیق) و حجم APK برنامه‌ها نشان داده می‌شود.
 */
package com.example.filemanager

import android.app.Activity
import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.UserHandle
import android.os.storage.StorageManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicBoolean

class FileManagerBridge(private val ctx: Context, private val web: WebView) {

    @Volatile private var cache: JSONObject? = null
    @Volatile private var cacheTime = 0L
    @Volatile private var cacheNeeds = ""
    private val scanning = AtomicBoolean(false)

    // همان پسوندهایی که در فایل HTML تعریف شده‌اند
    private val photos = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")
    private val videos = setOf("mp4", "mkv", "avi", "mov", "3gp", "webm")
    private val music = setOf("mp3", "wav", "m4a", "aac", "ogg", "flac")
    private val docs = setOf("pdf", "doc", "docx", "txt", "xls", "xlsx", "ppt", "pptx")
    private val archives = setOf("zip", "rar", "7z")

    /** فوری برمی‌گردد؛ اسکن سنگین در پس‌زمینه انجام می‌شود و نتیجه با window.__fmStats به صفحه فرستاده می‌شود. */
    @JavascriptInterface
    fun getStats(): String {
        val needs = needs()
        val key = needs.joinToString(",")
        val c = cache
        if (c == null || key != cacheNeeds || System.currentTimeMillis() - cacheTime > 30_000) scan()
        val out = c ?: JSONObject().put("categories", JSONObject()).put("apps", JSONArray())
        val (total, free) = storage()
        out.put("totalBytes", total).put("freeBytes", free).put("needs", JSONArray(needs))
        return out.toString()
    }

    /** kind = "files" یا "usage" */
    @JavascriptInterface
    fun requestPermission(kind: String) {
        web.post {
            try {
                if (kind == "files") {
                    if (Build.VERSION.SDK_INT >= 30) {
                        try {
                            ctx.startActivity(
                                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:" + ctx.packageName))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (e: Throwable) {
                            ctx.startActivity(
                                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    } else {
                        (ctx as? Activity)?.requestPermissions(
                            arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), 1)
                    }
                } else {
                    ctx.startActivity(
                        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            } catch (e: Throwable) {
            }
        }
    }

    // ───────────────────────── دسترسی‌ها ─────────────────────────
    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun hasUsageAccess(): Boolean {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        } else {
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun needs(): List<String> {
        val l = ArrayList<String>()
        if (!hasAllFiles()) l.add("files")
        if (!hasUsageAccess()) l.add("usage")
        return l
    }

    // ───────────────────────── حافظهٔ کل و آزاد ─────────────────────────
    private fun storage(): Pair<Long, Long> = try {
        val ssm = ctx.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
        Pair(ssm.getTotalBytes(StorageManager.UUID_DEFAULT), ssm.getFreeBytes(StorageManager.UUID_DEFAULT))
    } catch (e: Throwable) {
        val st = StatFs(Environment.getDataDirectory().path)
        Pair(st.totalBytes, st.availableBytes)
    }

    // ───────────────────────── اسکن ─────────────────────────
    private fun scan() {
        if (!scanning.compareAndSet(false, true)) return
        Thread {
            try {
                val key = needs().joinToString(",")
                val o = build()
                cache = o
                cacheNeeds = key
                cacheTime = System.currentTimeMillis()
                val (total, free) = storage()
                o.put("totalBytes", total).put("freeBytes", free).put("needs", JSONArray(needs()))
                val js = "window.__fmStats&&window.__fmStats(" + JSONObject.quote(o.toString()) + ")"
                web.post { web.evaluateJavascript(js, null) }
            } catch (e: Throwable) {
            } finally {
                scanning.set(false)
            }
        }.start()
    }

    private fun build(): JSONObject {
        val now = System.currentTimeMillis()
        val freshFrom = now - 14L * 24 * 3600 * 1000
        val root = Environment.getExternalStorageDirectory()
        val rootPath = root.path
        val rootLen = rootPath.length
        val dlPrefix = "$rootPath/Download/"
        val skipA = "$rootPath/Android/data"
        val skipB = "$rootPath/Android/obb"

        val acc = HashMap<String, LongArray>()
        fun add(k: String, len: Long) {
            val a = acc.getOrPut(k) { LongArray(2) }
            a[0]++
            a[1] += len
        }

        val big = PriorityQueue<Triple<String, String, Long>>(64, Comparator { a, b -> a.third.compareTo(b.third) })
        val dups = HashMap<String, ArrayList<String>>()
        val stack = java.util.ArrayDeque<File>()
        stack.push(root)
        while (stack.isNotEmpty()) {
            val dir = stack.pop()
            val list = dir.listFiles() ?: continue
            for (f in list) {
                val p = f.path
                if (p == skipA || p == skipB) continue
                if (Files.isSymbolicLink(f.toPath())) continue
                if (f.isDirectory) {
                    stack.push(f)
                    continue
                }
                val len = f.length()
                val name = f.name
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val k = when {
                    ext in photos -> "photos"
                    ext in videos -> "videos"
                    ext in music -> "music"
                    ext in docs -> "docs"
                    ext in archives -> "archives"
                    else -> "others"
                }
                add(k, len)
                if (p.startsWith(dlPrefix)) add("downloads", len)
                if (f.lastModified() >= freshFrom) add("fresh", len)
                if (len >= 1_000_000L) {
                    val parent = f.parent ?: ""
                    val rel = if (parent.length > rootLen) parent.substring(rootLen + 1) else ""
                    if (len >= 10_000_000L) {
                        big.add(Triple(name, rel, len))
                        if (big.size > 100) big.poll()
                    }
                    dups.getOrPut("$name|$len") { ArrayList() }.add(rel)
                }
            }
        }

        // ── برنامه‌ها ──
        val usage = hasUsageAccess()
        val pm = ctx.packageManager
        val ssm = ctx.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        class AppRow(val name: String, val bytes: Long, val date: String, val user: Boolean, val cache: Long)
        val rows = ArrayList<AppRow>()
        var appsBytes = 0L
        for (ai in pm.getInstalledApplications(0)) {
            val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            var bytes = 0L
            var cacheB = 0L
            var ok = false
            if (usage) {
                try {
                    val st = ssm.queryStatsForPackage(
                        StorageManager.UUID_DEFAULT, ai.packageName, UserHandle.getUserHandleForUid(ai.uid))
                    bytes = (if (isSys) 0L else st.appBytes) + st.dataBytes
                    cacheB = st.cacheBytes
                    ok = true
                } catch (e: Throwable) {
                }
            }
            if (!ok && !isSys) {
                bytes = File(ai.sourceDir).length()
                ai.splitSourceDirs?.forEach { bytes += File(it).length() }
            }
            val date = try {
                df.format(Date(pm.getPackageInfo(ai.packageName, 0).lastUpdateTime))
            } catch (e: Throwable) {
                ""
            }
            appsBytes += bytes
            rows.add(AppRow(pm.getApplicationLabel(ai).toString(), bytes, date, !isSys, cacheB))
        }
        rows.sortByDescending { it.bytes }

        // ── خروجی JSON ──
        val cats = JSONObject()
        for (k in listOf("photos", "videos", "music", "docs", "archives", "others", "downloads", "fresh")) {
            val a = acc[k] ?: LongArray(2)
            cats.put(k, JSONObject().put("count", a[0]).put("bytes", a[1]))
        }
        cats.put("apps", JSONObject().put("count", rows.size).put("bytes", appsBytes))

        val appsJson = JSONArray()
        for (r in rows) {
            appsJson.put(JSONObject().put("name", r.name).put("bytes", r.bytes).put("date", r.date).put("user", r.user))
        }

        val cacheJson = JSONArray()
        rows.filter { it.cache > 0 }.sortedByDescending { it.cache }.take(30).forEach {
            cacheJson.put(JSONObject().put("name", it.name).put("bytes", it.cache))
        }

        val largeJson = JSONArray()
        big.sortedByDescending { it.third }.forEach {
            largeJson.put(JSONObject().put("name", it.first).put("path", it.second).put("bytes", it.third))
        }

        val dupJson = JSONArray()
        dups.filter { it.value.size > 1 }.entries
            .sortedByDescending { (it.value.size - 1) * it.key.substringAfterLast('|').toLong() }
            .take(50).forEach { e ->
                val i = e.key.lastIndexOf('|')
                dupJson.put(JSONObject()
                    .put("name", e.key.substring(0, i))
                    .put("bytes", e.key.substring(i + 1).toLong())
                    .put("paths", JSONArray(e.value.take(20))))
            }

        return JSONObject()
            .put("categories", cats)
            .put("apps", appsJson)
            .put("cache", cacheJson)
            .put("largeFiles", largeJson)
            .put("duplicates", dupJson)
    }
}
