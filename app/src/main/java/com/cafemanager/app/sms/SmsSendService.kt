package com.cafemanager.app.sms

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.cafemanager.app.R
import com.cafemanager.app.data.AppDatabase
import com.cafemanager.app.data.SmsOutbox
import com.cafemanager.app.data.SmsStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * ارسال پیامک‌های صف با سیم‌کارت خود گوشی، یکی‌یکی و با فاصله.
 * صف در دیتابیس است؛ اگر برنامه بسته شد یا ارسال متوقف شد، از همان‌جا ادامه می‌یابد.
 */
class SmsSendService : Service() {

    companion object {
        val running = MutableStateFlow(false)
        /** دقیقه‌های باقی‌مانده تا دسته‌ی بعدی (۰ یعنی در حال مکث نیست) */
        val waitMinutes = MutableStateFlow(0)
        /** زمان (میلی‌ثانیه) شروع دسته‌ی بعدی؛ ۰ یعنی در مکث نیست */
        val nextBatchAt = MutableStateFlow(0L)
        const val BATCH_SIZE = 20
        const val ACTION_STOP = "com.cafemanager.app.SMS_STOP"
        private const val ACTION_SENT = "com.cafemanager.app.SMS_SENT"
        private const val CHANNEL = "sms_send"
        private const val NOTIF_ID = 4711
        private const val DONE_ID = 4712

        fun reasonFor(code: Int): String = when (code) {
            SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "خطای عمومی (اعتبار، آنتن یا محدودیت اپراتور)"
            SmsManager.RESULT_ERROR_RADIO_OFF -> "رادیو خاموش است (حالت پرواز؟)"
            SmsManager.RESULT_ERROR_NULL_PDU -> "متن یا شماره نامعتبر است"
            SmsManager.RESULT_ERROR_NO_SERVICE -> "گوشی آنتن نداشت"
            SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "سقف ارسال پیامک پر شده (محدودیت سیستم یا اپراتور)"
            SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE -> "شماره در لیست مجاز سیم‌کارت نیست"
            SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
            SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED -> "ارسال به این شماره مجاز نیست"
            else -> "خطای نامشخص (کد $code)"
        }

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, SmsSendService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, SmsSendService::class.java).setAction(ACTION_STOP))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var receiverRegistered = false

    // شناسه ردیف -> [تعداد بخش‌های منتظر نتیجه، ۱ اگر بخشی شکست خورده، کد خطا]
    private val waiting = ConcurrentHashMap<Long, IntArray>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra("id", -1L)
            val st = waiting[id] ?: return
            if (resultCode != Activity.RESULT_OK) {
                st[1] = 1
                if (st[2] == 0) st[2] = resultCode
            }
            st[0] = st[0] - 1
            if (st[0] <= 0) {
                waiting.remove(id)
                val failed = st[1] == 1
                val code = st[2]
                scope.launch {
                    val dao = AppDatabase.get(applicationContext).smsOutbox()
                    if (failed) dao.markFailed(id, reasonFor(code)) else dao.setStatus(id, SmsStatus.SENT)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            job?.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        startForeground(NOTIF_ID, notif("آماده‌سازی ارسال…"))
        running.value = true

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                this, receiver, IntentFilter(ACTION_SENT), ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cafemanager:sms").apply {
                acquire(12L * 60 * 60 * 1000)
            }
        }
        if (job?.isActive != true) {
            job = scope.launch {
                try {
                    runQueue()
                } finally {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runQueue() {
        val dao = AppDatabase.get(applicationContext).smsOutbox()
        val prefs = getSharedPreferences("sms_prefs", Context.MODE_PRIVATE)
        val sec = prefs.getInt("delaySec", 5).coerceIn(2, 120)
        val pauseMin = prefs.getInt("batchPauseMin", 10).coerceIn(1, 120)
        var inBatch = 0
        var batch = -1L
        var total = 0
        var sentCount = 0
        var failCount = 0

        while (true) {
            val item = dao.nextPending() ?: break
            if (item.batchId != batch) {
                batch = item.batchId
                total = dao.total(batch)
            }
            dao.markSubmitted(item.id, System.currentTimeMillis())
            val err: String? = try {
                sendOne(item)
            } catch (e: SecurityException) {
                "اجازه‌ی ارسال پیامک داده نشده"
            } catch (e: Exception) {
                "خطا در ارسال: ${e.javaClass.simpleName}"
            }
            if (err == null) sentCount++ else {
                failCount++
                waiting.remove(item.id)
                dao.markFailed(item.id, err)
            }
            val done = dao.processed(batch)
            postNotif(NOTIF_ID, notif("ارسال شد: $done از $total"))
            inBatch++
            delay(sec * 1000L)
            if (inBatch >= BATCH_SIZE && dao.nextPending() != null) {
                inBatch = 0
                nextBatchAt.value = System.currentTimeMillis() + pauseMin * 60_000L
                for (m in pauseMin downTo 1) {
                    waitMinutes.value = m
                    postNotif(NOTIF_ID, notif("استراحت بین دسته‌ها: $m دقیقه تا دسته‌ی بعد ($done از $total)"))
                    delay(60_000L)
                }
                waitMinutes.value = 0
                nextBatchAt.value = 0L
            }
        }

        // کمی صبر تا نتیجه آخرین پیامک‌ها از سیستم برسد
        if (batch != -1L) delay(8_000)
        if (batch != -1L) {
            postNotif(DONE_ID, doneNotif("پایان ارسال. ارسال‌شده: $sentCount، ناموفق: $failCount"))
        }
    }

    /** null یعنی با موفقیت به سیستم پیامک سپرده شد؛ در غیر این صورت علت خطا */
    private fun sendOne(item: SmsOutbox): String? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return "اجازه‌ی ارسال پیامک داده نشده"
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) return "این دستگاه سیم‌کارت/پیامک ندارد"

        val sm: SmsManager = if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION") SmsManager.getDefault()
        }
        val parts = sm.divideMessage(item.text)
        waiting[item.id] = intArrayOf(parts.size, 0, 0)

        val sentIntents = ArrayList<PendingIntent>()
        for (i in parts.indices) {
            val pi = PendingIntent.getBroadcast(
                this,
                (item.id * 16 + i).toInt(),
                Intent(ACTION_SENT).setPackage(packageName).putExtra("id", item.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            sentIntents.add(pi)
        }
        if (parts.size > 1) {
            sm.sendMultipartTextMessage(item.mobile, null, parts, sentIntents, null)
        } else {
            sm.sendTextMessage(item.mobile, null, item.text, sentIntents[0], null)
        }
        return null
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "ارسال پیامک گروهی", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun postNotif(id: Int, n: Notification) {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(id, n)
        } catch (e: Exception) {
        }
    }

    private fun openAppIntent(): PendingIntent? {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        return PendingIntent.getActivity(this, 2, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun notif(text: String): Notification {
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, SmsSendService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sms)
            .setContentTitle("ارسال پیامک گروهی")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "توقف", stopPi)
            .build()
    }

    private fun doneNotif(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sms)
            .setContentTitle("پیامک گروهی")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()

    override fun onDestroy() {
        running.value = false
        waitMinutes.value = 0
        nextBatchAt.value = 0L
        job?.cancel()
        if (receiverRegistered) {
            try { unregisterReceiver(receiver) } catch (e: Exception) { }
            receiverRegistered = false
        }
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        scope.cancel()
        super.onDestroy()
    }
}
