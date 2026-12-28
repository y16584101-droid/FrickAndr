package com.example.localagent

import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 画面を通さずに、直接書き換えられるもの。 */
enum class SystemKey(val key: String, val label: String, val hint: String) {
    BRIGHTNESS("brightness", "明るさ", "0-100|auto"),
    VOLUME("volume", "音量", "0-100"),
    RINGER("ringer", "着信モード", "normal|vibrate|silent"),
    DND("dnd", "おやすみモード", "on|off"),
    ROTATE("rotate", "画面の自動回転", "on|off"),
    TIMEOUT("screen_timeout", "画面が消えるまでの時間", "seconds"),
    FONT("font_size", "文字の大きさ", "80-200"),
    TORCH("flashlight", "ライト", "on|off"),
    ALARM("alarm", "アラーム", "HH:MM"),
    TIMER("timer", "タイマー", "seconds"),
    MEDIA("media", "音楽", "play|pause|next|previous"),
    PANEL("panel", "上から出る画面", "notifications|quick|recents"),
    LOCK("lock", "画面ロック", "now"),
    SCREENSHOT("screenshot", "スクリーンショット", "now"),
    ;

    /** LLMや入力の書き方の揺れを直す。受け付けられない値なら null。 */
    fun normalize(raw: String): String? {
        val value = raw.trim().lowercase()
        return when (this) {
            BRIGHTNESS -> if (value == "auto") value else percent(value, 0, 100)
            VOLUME -> percent(value, 0, 100)
            FONT -> percent(value, 80, 200)
            RINGER -> value.takeIf { it in setOf("normal", "vibrate", "silent") }
            DND, ROTATE, TORCH -> when (value) {
                "on", "true", "1" -> "on"
                "off", "false", "0" -> "off"
                else -> null
            }

            TIMEOUT -> number(value)?.coerceIn(15, 1_800)?.toString()
            TIMER -> number(value)?.takeIf { it in 1..86_400 }?.toString()
            ALARM -> CLOCK.matchEntire(value)?.let { m ->
                val (h, min) = m.destructured
                if (h.toInt() < 24 && min.toInt() < 60) "%02d:%02d".format(Locale.ROOT, h.toInt(), min.toInt()) else null
            }

            MEDIA -> value.takeIf { it in setOf("play", "pause", "next", "previous") }
            PANEL -> value.takeIf { it in setOf("notifications", "quick", "recents") }
            LOCK, SCREENSHOT -> "now"
        }
    }

    /** 終わったあとに見せる一文。 */
    fun describe(value: String): String = when (this) {
        BRIGHTNESS -> if (value == "auto") "明るさを自動にしました" else "明るさを$value%にしました"
        VOLUME -> "音量を$value%にしました"
        FONT -> "文字の大きさを$value%にしました"
        RINGER -> when (value) {
            "vibrate" -> "バイブにしました"
            "silent" -> "サイレントにしました"
            else -> "着信音が鳴るようにしました"
        }

        DND, ROTATE, TORCH -> "${label}を${if (value == "on") "オン" else "オフ"}にしました"
        TIMEOUT -> "画面が消えるまでの時間を${duration(value.toInt())}にしました"
        TIMER -> "${duration(value.toInt())}のタイマーを始めました"
        ALARM -> "${value}にアラームをかけました"
        MEDIA -> when (value) {
            "play" -> "再生しました"
            "pause" -> "一時停止しました"
            "next" -> "次の曲にしました"
            else -> "前の曲にしました"
        }

        PANEL -> when (value) {
            "notifications" -> "通知を開きました"
            "quick" -> "クイック設定パネルを開きました"
            else -> "最近使ったアプリを開きました"
        }

        LOCK -> "画面をロックしました"
        SCREENSHOT -> "スクリーンショットを撮りました"
    }

    private fun number(value: String): Int? = value.filter { it.isDigit() || it == '.' }.toDoubleOrNull()?.toInt()

    private fun percent(value: String, min: Int, max: Int): String? = number(value)?.coerceIn(min, max)?.toString()

    companion object {
        private val CLOCK = Regex("(\\d{1,2}):(\\d{2})")

        fun find(name: String): SystemKey? = entries.firstOrNull { it.key.equals(name, ignoreCase = true) }

        private fun duration(seconds: Int): String {
            val parts = listOf(seconds / 3600 to "時間", seconds % 3600 / 60 to "分", seconds % 60 to "秒")
            return parts.filter { it.first > 0 }.joinToString("") { "${it.first}${it.second}" }
        }
    }
}

/** 直接開ける設定ページ。[words] は、頼みごとの文と、ページの中のスイッチを見分けるのに使う。 */
enum class SettingsPage(val key: String, val label: String, val action: String, val words: List<String>) {
    WIFI("wifi", "Wi-Fi", Settings.ACTION_WIFI_SETTINGS, listOf("wi-fi", "wifi", "ワイファイ")),
    BLUETOOTH("bluetooth", "Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS, listOf("bluetooth", "ブルートゥース")),
    AIRPLANE("airplane", "機内モード", Settings.ACTION_AIRPLANE_MODE_SETTINGS, listOf("機内モード", "airplane")),
    LOCATION("location", "位置情報", Settings.ACTION_LOCATION_SOURCE_SETTINGS, listOf("位置情報", "gps", "location")),
    NFC("nfc", "NFC", Settings.ACTION_NFC_SETTINGS, listOf("nfc")),
    DISPLAY("display", "ディスプレイ", Settings.ACTION_DISPLAY_SETTINGS, listOf("ディスプレイ", "画面設定")),
    SOUND("sound", "サウンド", Settings.ACTION_SOUND_SETTINGS, listOf("サウンド", "音の設定")),
    BATTERY("battery", "バッテリー", Settings.ACTION_BATTERY_SAVER_SETTINGS, listOf("省電力", "バッテリーセーバー")),
    STORAGE("storage", "ストレージ", Settings.ACTION_INTERNAL_STORAGE_SETTINGS, listOf("ストレージ", "空き容量")),
    APPS("apps", "アプリ", Settings.ACTION_APPLICATION_SETTINGS, listOf("アプリ一覧", "アプリの設定")),
    LANGUAGE("language", "言語", Settings.ACTION_LOCALE_SETTINGS, listOf("言語")),
    DATE("date", "日付と時刻", Settings.ACTION_DATE_SETTINGS, listOf("日付と時刻")),
    MAIN("main", "設定", Settings.ACTION_SETTINGS, listOf("設定")),
    ;

    companion object {
        fun find(name: String): SettingsPage? = entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
    }
}

/** この操作に足りない許可。 */
enum class Need(val title: String, val reason: String, val button: String) {
    ACCESSIBILITY("画面の操作をオンにしてください", "ほかのアプリをタップしたり、画面を読んだりするのに使います。", "設定を開く"),
    WRITE_SETTINGS("設定の書き換えを許可してください", "明るさ、自動回転、文字の大きさなどを直接変えるのに使います。", "許可の画面を開く"),
    POLICY("サイレントの切り替えを許可してください", "サイレントとおやすみモードを切り替えるのに使います。", "許可の画面を開く"),
    MODEL(
        "考えるためのモデルがまだ使えません",
        "Downloadにモデルのファイルを置くか、オンラインAIを選ぶと答えられます。ライト、明るさ、アプリを開くといった頼みは、モデルがなくても使えます。",
        "モデルの設定を開く",
    ),
    ONLINE_KEY("オンラインAIの準備が必要です", OnlineEngine.NO_KEY, "オンラインAIの設定を開く"),
    MODEL_FAILED("モデルが答えられませんでした", "モデルはありますが、うまく動きませんでした。", "もう一度"),
}

/** 書き換えの結果。[need] があるときは、許可がなくてまだ変えていない。 */
data class PhoneResult(val success: Boolean, val message: String, val need: Need? = null)

/** 会話から見たスマホ。実体は [PhoneControl]、テストでは差し替える。 */
interface Phone {
    suspend fun apps(): List<AppEntry>
    fun change(key: SystemKey, value: String): PhoneResult
    fun open(action: AgentAction): PhoneResult
    fun facts(): String
}

/** root なしで公式に認められている方法だけで、スマホの設定を書き換えたり画面を開いたりする。 */
class PhoneControl(
    private val context: Context,
    private val service: () -> AccessibilityService?,
) : Phone {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val camera = context.getSystemService(CameraManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)

    override suspend fun apps(): List<AppEntry> = withContext(Dispatchers.IO) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        context.packageManager.queryIntentActivities(intent, 0)
            .map { AppEntry(it.loadLabel(context.packageManager).toString(), it.activityInfo.packageName) }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
    }

    override fun facts(): String {
        val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd (E) HH:mm", Locale.JAPAN))
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return "now $now; battery $level%${if (battery.isCharging) " charging" else ""}"
    }

    override fun change(key: SystemKey, value: String): PhoneResult {
        val missing = missingPermission(key, value)
        if (missing != null) return PhoneResult(false, missing.title, missing)
        return try {
            if (apply(key, value)) {
                PhoneResult(true, key.describe(value))
            } else {
                PhoneResult(false, "${key.label}を変えられませんでした")
            }
        } catch (e: SecurityException) {
            PhoneResult(false, "${key.label}の変更をシステムに断られました")
        } catch (e: IllegalArgumentException) {
            PhoneResult(false, "${key.label}を変えられませんでした")
        } catch (e: CameraAccessException) {
            PhoneResult(false, "ほかのアプリがカメラを使っているため、ライトを使えません")
        } catch (e: ActivityNotFoundException) {
            PhoneResult(false, "時計アプリが見つかりません")
        }
    }

    private fun missingPermission(key: SystemKey, value: String): Need? = when (key) {
        SystemKey.BRIGHTNESS, SystemKey.ROTATE, SystemKey.TIMEOUT, SystemKey.FONT ->
            Need.WRITE_SETTINGS.takeUnless { Settings.System.canWrite(context) }

        SystemKey.DND -> Need.POLICY.takeUnless { notifications.isNotificationPolicyAccessGranted }
        SystemKey.RINGER -> {
            val touchesSilent = value == "silent" || audio.ringerMode == AudioManager.RINGER_MODE_SILENT
            Need.POLICY.takeIf { touchesSilent && !notifications.isNotificationPolicyAccessGranted }
        }

        SystemKey.PANEL, SystemKey.LOCK, SystemKey.SCREENSHOT -> Need.ACCESSIBILITY.takeIf { service() == null }
        else -> null
    }

    private fun apply(key: SystemKey, value: String): Boolean {
        val on = value == "on"
        return when (key) {
            SystemKey.BRIGHTNESS -> if (value == "auto") {
                put(Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
            } else {
                put(Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL) &&
                    put(Settings.System.SCREEN_BRIGHTNESS, (value.toInt() * 255 / 100).coerceAtLeast(1))
            }

            SystemKey.ROTATE -> put(Settings.System.ACCELEROMETER_ROTATION, if (on) 1 else 0)
            SystemKey.TIMEOUT -> put(Settings.System.SCREEN_OFF_TIMEOUT, value.toInt() * 1_000)
            SystemKey.FONT ->
                Settings.System.putFloat(context.contentResolver, Settings.System.FONT_SCALE, value.toInt() / 100f)

            SystemKey.VOLUME -> {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                audio.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    Math.round(max * value.toInt() / 100f),
                    AudioManager.FLAG_SHOW_UI,
                )
                true
            }

            SystemKey.RINGER -> {
                audio.ringerMode = when (value) {
                    "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
                    "silent" -> AudioManager.RINGER_MODE_SILENT
                    else -> AudioManager.RINGER_MODE_NORMAL
                }
                true
            }

            SystemKey.DND -> {
                notifications.setInterruptionFilter(
                    if (on) {
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    } else {
                        NotificationManager.INTERRUPTION_FILTER_ALL
                    },
                )
                true
            }

            SystemKey.TORCH -> {
                val id = camera.cameraIdList.firstOrNull {
                    val info = camera.getCameraCharacteristics(it)
                    info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                        info.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                } ?: return false
                camera.setTorchMode(id, on)
                true
            }

            SystemKey.ALARM -> start(
                Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, value.substringBefore(':').toInt())
                    .putExtra(AlarmClock.EXTRA_MINUTES, value.substringAfter(':').toInt())
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
            )

            SystemKey.TIMER -> start(
                Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, value.toInt())
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
            )

            SystemKey.MEDIA -> {
                val code = when (value) {
                    "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    else -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                }
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                true
            }

            SystemKey.PANEL -> global(
                when (value) {
                    "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                    "quick" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                    else -> AccessibilityService.GLOBAL_ACTION_RECENTS
                },
            )

            SystemKey.LOCK -> global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            SystemKey.SCREENSHOT -> global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
        }
    }

    /** アプリ、設定ページ、Playストア、アンインストールの確認画面を開く。 */
    override fun open(action: AgentAction): PhoneResult = try {
        when (action) {
            is AgentAction.LaunchApp -> {
                val intent = context.packageManager.getLaunchIntentForPackage(action.packageName)
                if (intent == null) {
                    PhoneResult(false, "${action.packageName} を起動できません")
                } else {
                    start(intent.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                    PhoneResult(true, "アプリを開きました")
                }
            }

            is AgentAction.OpenSettings -> {
                start(Intent(action.page.action))
                PhoneResult(true, "設定の「${action.page.label}」を開きました")
            }

            is AgentAction.SearchStore -> {
                val uri = Uri.parse("market://search").buildUpon()
                    .appendQueryParameter("q", action.query)
                    .appendQueryParameter("c", "apps")
                    .build()
                start(Intent(Intent.ACTION_VIEW, uri).setPackage(PLAY_STORE))
                PhoneResult(true, "Playストアで「${action.query}」を探しました")
            }

            is AgentAction.Uninstall -> {
                @Suppress("DEPRECATION")
                start(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", action.packageName, null)))
                PhoneResult(true, "アンインストールの確認画面を開きました")
            }

            else -> PhoneResult(false, "この操作は画面を開くものではありません")
        }
    } catch (e: ActivityNotFoundException) {
        PhoneResult(false, "この画面は、このスマホでは開けません")
    } catch (e: SecurityException) {
        PhoneResult(false, "システムに断られました")
    }

    private fun start(intent: Intent): Boolean {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    private fun put(name: String, value: Int): Boolean = Settings.System.putInt(context.contentResolver, name, value)

    private fun global(id: Int): Boolean = service()?.performGlobalAction(id) == true

    private companion object {
        const val PLAY_STORE = "com.android.vending"
    }
}
