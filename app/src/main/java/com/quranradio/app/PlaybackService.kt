package com.quranradio.app

import android.app.PendingIntent
import org.json.JSONObject
import org.json.JSONArray
import android.os.Build
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Equalizer
import android.media.audiofx.BassBoost
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/** خدمة تشغيل في الخلفية مع إشعار تحكم وشاشة القفل */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        // مُحلِّل الصوت: نسخة من الصوت الفعلي تذهب إلى LevelSink لحساب أعمدة الصوت
        val renderers = object : DefaultRenderersFactory(this) {
            @Suppress("DEPRECATION")
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder()
                    .setAudioProcessors(arrayOf(TeeAudioProcessor(LevelSink())))
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
        }
        // اتصال بهوية متصفح، ومع السماح بالتحويل بين http و https (بعض الإذاعات مثل القاهرة تحتاجه)
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000).setReadTimeoutMs(20000)
        val player = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(http))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(), true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        // جلسة صوت ثابتة نربط بها المعادل الصوتي
        runCatching {
            val sid = (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).generateAudioSessionId()
            player.setAudioSessionId(sid)
            Fx.attach(sid)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaSession.Builder(this, player).setSessionActivity(open).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** عند سحب التطبيق من قائمة التطبيقات المفتوحة: إيقاف البث وإغلاق الخدمة نهائياً */
    override fun onTaskRemoved(rootIntent: Intent?) {
        session?.player?.run { stop(); clearMediaItems(); release() }
        session?.release(); session = null
        androidx.core.app.ServiceCompat.stopForeground(this, androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        // إنهاء العملية بالكامل حتى لا يبقى أي شيء يعمل في الخلفية
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun onDestroy() {
        Fx.release()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}

/**
 * المعادل الصوتي: يعمل على صوت المشغّل الأصلي (مُعرّف جلسة الصوت الخاص به).
 * الإعدادات تُحفظ هنا وتُطبّق فور إنشاء المشغّل، حتى لو أُرسلت من الواجهة قبله.
 */
object Fx {
    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private var loud: LoudnessEnhancer? = null
    private var on = false
    private var gains = IntArray(0)   // ميلي ديسيبل لكل نطاق
    private var bassStrength = 0      // 0..1000
    private var boostMb = 0           // 0..1000 ميلي ديسيبل

    @Synchronized fun attach(sessionId: Int) {
        release()
        if (sessionId == 0) return
        eq = runCatching { Equalizer(0, sessionId) }.getOrNull()
        bass = runCatching { BassBoost(0, sessionId) }.getOrNull()
        if (Build.VERSION.SDK_INT >= 19) loud = runCatching { LoudnessEnhancer(sessionId) }.getOrNull()
        apply()
    }

    @Synchronized fun release() {
        runCatching { eq?.release() }; runCatching { bass?.release() }; runCatching { loud?.release() }
        eq = null; bass = null; loud = null
    }

    /** وصف المعادل للواجهة: الترددات وحدود الرفع والخفض */
    @Synchronized fun info(): String {
        val e = eq
        val o = JSONObject()
        if (e == null) {
            // قيم افتراضية شائعة حتى ترسم الواجهة الأشرطة قبل بدء التشغيل
            o.put("bands", JSONArray(listOf(60, 230, 910, 3600, 14000))); o.put("min", -1500); o.put("max", 1500); o.put("ready", false)
        } else runCatching {
            val n = e.numberOfBands.toInt()
            o.put("bands", JSONArray((0 until n).map { e.getCenterFreq(it.toShort()) / 1000 }))
            val r = e.bandLevelRange
            o.put("min", r[0].toInt()); o.put("max", r[1].toInt()); o.put("ready", true)
        }
        o.put("bass", bass != null); o.put("boost", loud != null)
        return o.toString()
    }

    // الإعدادات من الواجهة: on, gains (ميلي ديسيبل لكل نطاق), bass 0..1000, boost 0..1000
    @Synchronized fun set(json: String) {
        runCatching {
            val j = JSONObject(json)
            on = j.optBoolean("on", false)
            val g = j.optJSONArray("gains")
            gains = if (g == null) IntArray(0) else IntArray(g.length()) { g.optInt(it) }
            bassStrength = j.optInt("bass", 0).coerceIn(0, 1000)
            boostMb = j.optInt("boost", 0).coerceIn(0, 1000)
        }
        apply()
    }

    private fun apply() {
        eq?.let { e ->
            runCatching {
                val n = e.numberOfBands.toInt(); val r = e.bandLevelRange
                for (i in 0 until n) {
                    val v = if (on && i < gains.size) gains[i] else 0
                    e.setBandLevel(i.toShort(), v.coerceIn(r[0].toInt(), r[1].toInt()).toShort())
                }
                e.setEnabled(on)
            }
        }
        bass?.let { b -> runCatching { if (b.strengthSupported) b.setStrength((if (on) bassStrength else 0).toShort()); b.setEnabled(on && bassStrength > 0) } }
        if (Build.VERSION.SDK_INT >= 19) loud?.let { l -> runCatching { l.setTargetGain(if (on) boostMb else 0); l.setEnabled(on && boostMb > 0) } }
    }
}
