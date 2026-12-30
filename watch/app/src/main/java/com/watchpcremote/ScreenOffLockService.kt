package com.watchpcremote

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast

/**
 * 9.6.7：手表熄屏后自动锁电脑(后台守护)。
 *
 * 设计要点(兼顾「后台可见且可靠」与「前台删掉后台必须结束」)：
 *  - 前台 Service(startForeground + 低打扰常驻通知，foregroundServiceType=specialUse)：
 *    让 Wear OS「查看后台活动」能列出本应用及运行时长，同时避免熄屏后服务被系统冻结；
 *    onStartCommand 仍返回 START_NOT_STICKY，系统杀掉后不会自动重建。
 *  - 三重触发保障(修复 20 秒倒计时不生效)：
 *    1) 动态注册 ACTION_SCREEN_OFF / ACTION_SCREEN_ON，熄屏时记录时间戳并启动倒计时；
 *    2) AlarmManager.setExactAndAllowWhileIdle 安排到点闹钟，避免 Wear OS Doze 把 Handler 定时器延后；
 *    3) 前台服务每 2 秒轮询 PowerManager.isScreenOn()，漏收熄屏广播也能补启动，并立即按已熄屏时长结算。
 *  - 倒计时期间持限时 PARTIAL_WAKE_LOCK，防止手表进入 Doze 后定时器被拖慢。
 *  - 9.6.5：只有「开关开 + 已连接电脑」时才启动前台服务；未连接电脑不启动、不显示通知、不额外耗电。
 *    断开连接时给 15 秒宽限期再停服务，避免熄屏瞬间蓝牙状态波动误杀守护。
 *  - onTaskRemoved()：用户把前台任务从最近任务划掉时，立即取消倒计时/闹钟、注销广播与 HID 注册、
 *    停止服务并结束进程，确保后台不会残留或把进程重新拉起。
 */
class ScreenOffLockService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var registered = false
    private var pending = false
    /** 本次熄屏的 elapsedRealtime 时间戳，供轮询兜底按实际已过时间结算 */
    private var screenOffAt = 0L
    /** 9.6.9：已断连的起始时间，超过宽限期即自行停掉前台服务，不依赖外部回调 */
    private var disconnectedSince = 0L
    /** 9.7.3：测试倒计时通知上显示的剩余秒数，-1 表示等待熄屏 */
    private var testRemainSec = -1
    /** 9.7.3：测试模式以熄屏/亮屏广播为准，兼容 AOD 常亮下 isScreenOn 仍返回 true */
    private var screenOffByBroadcast = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // 9.7.3：测试模式统一由 pollRunnable 单一状态机驱动，
                    // 熄屏广播置位并触发立即复查，不再单独启动倒计时，避免多路径互相取消
                    if (testMode) {
                        screenOffByBroadcast = true
                        handler.removeCallbacks(pollRunnable)
                        // 9.8.0：必须 post pollRunnable 本身，否则 removeCallbacks 移不掉匿名 Runnable，
                        // 会与 1 秒定时轮询并存形成双份状态机
                        handler.post(pollRunnable)
                    } else onScreenOff()
                }
                Intent.ACTION_SCREEN_ON -> {
                    // 9.7.3：亮屏广播延迟 600ms 复查，避开 Wear OS 熄屏瞬间的 SCREEN_ON 抖动
                    if (testMode) {
                        screenOffByBroadcast = false
                        handler.removeCallbacks(pollRunnable)
                        handler.postDelayed(pollRunnable, 600L)
                    } else {
                        toStandby()
                    }
                }
            }
        }
    }

    private val lockRunnable = Runnable { fireLock() }
    /** 9.6.23：Win+L 幂等补发一次，降低熄屏瞬间 HID 报告被吞导致锁不上的概率 */
    private val retryLockRunnable = Runnable {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val s = Settings(this@ScreenOffLockService)
            if (pm?.isScreenOn != false || !s.screenOffAutoLock) {
                releaseWakeLock()
                return@Runnable
            }
            val hid = HidDeviceManager.get(this@ScreenOffLockService)
            if (hid.verifyConnection()) {
                hid.tapKeys(KeyMap.MOD_LGUI, 0x0F)
                Log.d(TAG, "已补发一次 Win+L 自动锁屏")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "补发锁屏失败", e)
        } finally {
            releaseWakeLock()
        }
    }

    /** 9.7.2：测试中途亮屏退回「等待熄屏」状态，保留通知与后台服务 */
    private fun resetToTestWait() {
        if (!testMode) return
        cancelPending(null)
        testCounting = false
        testPaused = true
        testRemainSec = -1
        testWaitStartMs = SystemClock.elapsedRealtime()
        screenOffAt = 0L
        screenOffByBroadcast = false
        standbyMode = false
        startAsForeground()
        Log.d(TAG, "测试退回等待熄屏状态，通知与后台服务保持")
    }

    /** 发 Win+L 后 700ms 再补发一次(仅屏幕仍灭时)，提高熄屏锁屏成功率 */
    private fun sendWinLockWithRetry(hid: HidDeviceManager) {
        hid.tapKeys(KeyMap.MOD_LGUI, 0x0F)
        acquireWakeLock(3_000L)
        handler.removeCallbacks(retryLockRunnable)
        handler.postDelayed(retryLockRunnable, 700L)
    }
    /** 每 2 秒检查一次连接与屏幕状态：断连超时即结束守护；兜底漏收熄屏广播或 Handler 被延后 */
    private val pollRunnable = object : Runnable {
        override fun run() {
            try {
                // 9.7.3：测试模式唯一状态机(每秒轮询 PowerManager.isScreenOn)——
                // 等待熄屏 → 连续熄屏满 20 秒 → 发「测试正常」通知；
                // 中途亮屏只退回等待并保留通知，不再依赖广播/独立定时器，避免多路径互相取消
                if (testMode) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val physicallyOn = pm?.isScreenOn ?: true
                    // 广播优先：收到 SCREEN_OFF 且未收到 SCREEN_ON 就认定熄屏（AOD 兼容）；
                    // 广播漏收时以 PowerManager.isScreenOn 兜底
                    val screenOn = !screenOffByBroadcast && physicallyOn
                    val now = SystemClock.elapsedRealtime()
                    if (screenOn) {
                        if (testCounting) {
                            Log.d(TAG, "测试倒计时中途亮屏，退回等待熄屏状态")
                            resetToTestWait()
                        } else if (now - testWaitStartMs >= TEST_WAIT_TIMEOUT_MS) {
                            Log.d(TAG, "测试等待熄屏超时，静默结束")
                            cancelPending(null)
                            stopSelf()
                            return
                        }
                    } else {
                        if (!testCounting) {
                            testCounting = true
                            testPaused = false
                            testWaitStartMs = now
                            screenOffAt = now
                            cancelPending(null)
                            acquireWakeLock(TEST_DELAY_MS + 10_000L)
                            pending = true
                            Log.d(TAG, "测试开始连续熄屏计时，${TEST_DELAY_MS}ms 后发通知")
                        }
                        val elapsed = now - screenOffAt
                        val remain = ((TEST_DELAY_MS - elapsed) / 1_000L).coerceAtLeast(0L).toInt()
                        if (remain != testRemainSec) {
                            testRemainSec = remain
                            startAsForeground() // 每秒刷新通知上的剩余秒数
                        }
                        if (elapsed >= TEST_DELAY_MS) {
                            fireLock()
                        }
                    }
                    handler.removeCallbacks(this)
                    handler.postDelayed(this, 1_000L)
                    return
                }
                val s = Settings(this@ScreenOffLockService)
                val hid = HidDeviceManager.get(this@ScreenOffLockService)
                val connected = s.screenOffAutoLock && hid.verifyConnection()
                if (!connected) {
                    // 明确断连(ACL 广播/HID 回调/蓝牙关闭)立即结束；仅状态抖动才给 15 秒宽限
                    val grace = if (hid.hasConfirmedDisconnect()) 0L else DISCONNECT_GRACE_MS
                    if (disconnectedSince == 0L) disconnectedSince = SystemClock.elapsedRealtime()
                    if (SystemClock.elapsedRealtime() - disconnectedSince >= grace) {
                        Log.d(TAG, "确认蓝牙已断开或功能已关闭，结束熄屏守护前台服务")
                        stopSelf()
                        return
                    }
                } else {
                    disconnectedSince = 0L
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val screenOn = pm?.isScreenOn ?: true
                    if (screenOn) {
                        // 9.6.26：亮屏取消倒计时/闹钟/唤醒锁/轮询，转回轻量待命，保留后台进程可见
                        Log.d(TAG, "轮询发现屏幕已亮，转为轻量待命")
                        toStandby()
                        return
                    }
                    if (!pending) {
                        Log.d(TAG, "轮询发现屏幕已灭但未启动倒计时，补启动")
                        onScreenOff()
                    } else {
                        val elapsed = SystemClock.elapsedRealtime() - screenOffAt
                        if (elapsed >= s.screenOffLockDelayMs) {
                            Log.d(TAG, "轮询发现倒计时已到点(${elapsed}ms)，立即执行锁屏")
                            fireLock()
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "轮询屏幕状态失败", e)
            }
            handler.removeCallbacks(this)
            handler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, filter)
            registered = true
        } catch (e: Throwable) {
            Log.w(TAG, "注册熄屏广播失败", e)
        }
        // 9.6.26：轮询只在熄屏倒计时期间启动；亮屏待命期间不跑 2 秒轮询，避免额外耗电与启动竞态
        handler.removeCallbacks(pollRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (intent?.action == ACTION_FIRE_LOCK) {
                // 9.8.0：测试模式下绝不接受真实守护残留闹钟触发，否则会跳过 20 秒倒计时
                // 直接误报「测试正常」（用户反馈刚启动测试、熄屏再点亮就显示测试完成）
                if (testMode) {
                    Log.d(TAG, "测试模式忽略真实守护的到点闹钟")
                    return START_NOT_STICKY
                }
                Log.d(TAG, "闹钟到点，执行自动锁屏")
                fireLock(fromAlarm = true)
                return START_NOT_STICKY
            }
            if (intent?.action == ACTION_TEST) {
                // 9.6.25：锁屏设置页「熄屏守护测试」：先进入等待熄屏状态，
                // 收到真正熄屏广播后开始固定 20 秒倒计时，到点只发通知，绝不发送任何锁屏键
                // 9.6.27：清掉此前真实守护残留的倒计时/闹钟/待命态，并启动 2 秒轮询兜底
                // （等待熄屏 90 秒超时、漏收熄屏广播、熄屏后 20 秒到点都靠轮询兜底）
                stopHandler.removeCallbacksAndMessages(null)
                cancelPending(null)
                // 9.8.0：清掉上一次测试残留的结果通知，避免点亮屏幕时误看成刚测试完成
                try {
                    (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(TEST_RESULT_NOTIFICATION_ID)
                } catch (ignored: Throwable) {}
                standbyMode = false
                testCounting = false
                testPaused = false
                testRemainSec = -1
                testWaitStartMs = SystemClock.elapsedRealtime()
                screenOffAt = 0L
                screenOffByBroadcast = false
                startAsForeground()
                handler.removeCallbacks(pollRunnable)
                handler.postDelayed(pollRunnable, 1_000L)
                Log.d(TAG, "熄屏守护测试已启动，等待熄屏后固定 20 秒检测")
                return START_NOT_STICKY
            }
            if (intent?.action == ACTION_STANDBY) {
                toStandby()
                return START_NOT_STICKY
            }
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val s = Settings(this)
            if (!s.screenOffAutoLock || !HidDeviceManager.get(this).verifyConnection()) {
                Log.d(TAG, "未连接电脑或功能已关闭，不启动熄屏守护")
                stopSelf()
                return START_NOT_STICKY
            }
            // 9.6.23：倒计时进行中收到重复 start 不重置，避免锁屏时间被反复推后
            if (pending) return START_NOT_STICKY
            // 9.6.26：已在轻量待命且屏幕仍亮时无需重复 startForeground
            if (standbyMode && pm?.isScreenOn != false) return START_NOT_STICKY
            // 取消可能残留的「延迟停止」任务
            stopHandler.removeCallbacksAndMessages(null)
            if (pm?.isScreenOn != false) {
                toStandby()
            } else {
                onScreenOff()
                Log.d(TAG, "熄屏守护已启动(前台服务)，等待=${s.screenOffLockDelayMs}ms")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "启动检查失败", e)
        }
        return START_NOT_STICKY
    }

    /** 9.6.26：亮屏且已连电脑时只显示轻量待命通知，不持唤醒锁、不排闹钟、不跑轮询 */
    private fun toStandby() {
        try {
            val s = Settings(this)
            if (!testMode && (!s.screenOffAutoLock || !HidDeviceManager.get(this).verifyConnection())) {
                Log.d(TAG, "未连接电脑或开关已关闭，彻底停止守护服务")
                stopSelf()
                return
            }
            cancelPending(null)
            standbyMode = true
            handler.removeCallbacks(pollRunnable)
            startAsForeground()
            Log.d(TAG, "已转为亮屏后台待命(仅通知，无唤醒锁/闹钟/轮询)")
        } catch (e: Throwable) {
            Log.w(TAG, "转后台待命失败", e)
        }
    }

    /** 转为前台服务：系统「查看后台活动」可见、熄屏定时不被冻结；通知低打扰不响铃不震动 */
    private fun startAsForeground() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "手表熄屏锁屏守护",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "手表熄屏后自动锁电脑"
                    setShowBadge(false)
                    enableVibration(false)
                    enableLights(false)
                }
                nm.createNotificationChannel(ch)
            }
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mouse)
                .setLargeIcon(appIconBitmap())
                .setContentTitle("腕上PC熄屏守护")
                .setContentText(
                    when {
                        testMode && testCounting -> "熄屏测试中 · 剩余约 ${testRemainSec.coerceAtLeast(0)} 秒，不会锁电脑"
                        testMode && testPaused -> "测试已暂停，请重新熄屏 · 连续20秒后发通知"
                        testMode -> "测试已开始，请熄灭屏幕 · 20秒后检测，不会锁电脑"
                        standbyMode -> "已连接电脑，后台待命 · 熄屏后自动锁电脑"
                        else -> "手表熄屏后自动锁电脑 · 划掉前台即结束"
                    }
                )
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .build()
            startForeground(NOTIFICATION_ID, n)
        } catch (e: Throwable) {
            Log.w(TAG, "启动前台服务失败", e)
        }
    }

    /** 9.6.25：通知大图标使用应用图标（彩色鼠标） */
    private fun appIconBitmap(): Bitmap? {
        return try {
            val d = getDrawable(R.drawable.ic_launcher) ?: return null
            val size = d.intrinsicWidth.coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, canvas.width, canvas.height)
            d.draw(canvas)
            bmp
        } catch (e: Throwable) {
            Log.w(TAG, "加载应用图标失败", e)
            null
        }
    }

    /** 9.6.25：测试完整通过才发系统通知；独立通知 ID，避免被前台服务移除 */
    private fun notifyTestResult() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channelId = "screen_off_guard_test_result"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    channelId,
                    "熄屏守护测试结果",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "熄屏守护测试完成提示"
                    setShowBadge(false)
                    enableVibration(true)
                    enableLights(true)
                }
                nm.createNotificationChannel(ch)
            }
            val n = Notification.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_stat_mouse)
                .setLargeIcon(appIconBitmap())
                .setContentTitle("腕上PC熄屏守护")
                .setContentText("测试正常，熄屏守护可用（20秒倒计时完成，未锁屏）")
                .setCategory(Notification.CATEGORY_STATUS)
                .setPriority(Notification.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.cancel(NOTIFICATION_ID)
            nm.notify(TEST_RESULT_NOTIFICATION_ID, n)
            Log.d(TAG, "已发送「测试正常，熄屏守护可用」通知")
        } catch (e: Throwable) {
            Log.w(TAG, "发送测试结果通知失败", e)
        }
    }

    /** 熄屏：若功能开启且电脑已连接，启动倒计时 + 精确闹钟 */
    private fun onScreenOff() {
        try {
            val s = Settings(this)
            if (!testMode && !s.screenOffAutoLock) {
                toStandby()
                return
            }
            val hid = HidDeviceManager.get(this)
            // 9.6.23：用 verifyConnection() 向蓝牙栈核实真实连接，避免 StateFlow 瞬时状态误判；测试模式豁免
            if (!testMode && !hid.verifyConnection()) {
                Log.d(TAG, "熄屏但未连接电脑，不启动锁屏倒计时")
                toStandby()
                return
            }
            cancelPending(null)
            standbyMode = false
            startAsForeground()
            val delayMs = if (testMode) TEST_DELAY_MS else s.screenOffLockDelayMs
            screenOffAt = SystemClock.elapsedRealtime()
            acquireWakeLock(delayMs)
            pending = true
            handler.postDelayed(lockRunnable, delayMs)
            // 测试模式不排闹钟：避免闹钟重启服务后 testMode 丢失误发锁屏键
            if (!testMode) scheduleAlarm(delayMs)
            handler.removeCallbacks(pollRunnable)
            handler.postDelayed(pollRunnable, 2_000L)
            Log.d(TAG, if (testMode) "熄屏守护测试，${delayMs}ms 后仅提示" else "熄屏，${delayMs}ms 后自动锁屏(闹钟+定时器+轮询三重保障)")
        } catch (e: Throwable) {
            Log.w(TAG, "处理熄屏失败", e)
        }
    }

    /** 精确闹钟：即使手表进入 Doze，到点也能把服务唤醒执行锁屏 */
    private fun scheduleAlarm(delayMs: Long) {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = lockPendingIntent()
            val triggerAt = System.currentTimeMillis() + delayMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "设置精确闹钟失败", e)
        }
    }

    private fun cancelAlarm() {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.cancel(lockPendingIntent())
        } catch (e: Throwable) {
            Log.w(TAG, "取消闹钟失败", e)
        }
    }

    private fun lockPendingIntent(): PendingIntent {
        val i = Intent(this, ScreenOffLockService::class.java).setAction(ACTION_FIRE_LOCK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getService(this, 0, i, flags)
    }

    /**
     * 到点执行锁屏：0=固定 Win+L；1=跟随主页「锁屏」按钮的锁屏方式。
     * 9.6.23：执行前必须复查屏幕仍处于熄灭状态——亮屏瞬间闹钟/定时器恰好到点时，
     * 绝不能误发锁屏键把刚唤醒的电脑锁掉；同时防止定时器与闹钟重复执行两次。
     */
    private fun fireLock(fromAlarm: Boolean = false) {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        // 9.7.3：测试模式以熄屏广播为准（AOD 下 isScreenOn 可能仍为 true），
        // 真实守护仍严格按 isScreenOn 复查，防止刚点亮手表就把电脑锁掉
        val screenOn = if (testMode) !screenOffByBroadcast && (pm?.isScreenOn != false)
                       else pm?.isScreenOn != false
        if (screenOn) {
            Log.d(TAG, "屏幕已亮，取消本次自动锁屏")
            if (testMode) {
                // 9.7.3：测试到点时恰好亮屏，退回等待熄屏并保留通知，不结束测试
                resetToTestWait()
            } else {
                toStandby()
            }
            return
        }
        // 9.8.0：测试成功必须满足「确实连续熄屏满 20 秒」，任何残留定时器/闹钟提前触发
        // 都退回等待熄屏重新计时，绝不误报「测试正常」
        if (testMode) {
            if (fromAlarm || !testCounting || screenOffAt <= 0L ||
                SystemClock.elapsedRealtime() - screenOffAt < TEST_DELAY_MS - 500L
            ) {
                Log.d(TAG, "测试连续熄屏未满 20 秒，忽略提前触发并退回等待熄屏")
                resetToTestWait()
                return
            }
        }
        if (!pending && !fromAlarm) return
        pending = false
        screenOffAt = 0L
        cancelAlarm()
        // 9.6.27：唤醒锁要覆盖到按键「按下 + 30ms 松开」全部发完（含 700ms 补发），
        // 不能在发键前就释放，否则熄屏后 CPU 被冻结会让松开报告延后/丢失，
        // Windows 只收到半截按键时发出「噔」的错误提示音却不锁屏。
        if (testMode) {
            // 9.6.25：完整走完 20 秒熄屏倒计时且屏幕仍灭，才发「测试正常」系统通知，
            // 绝不发送任何 HID 锁屏键；中途亮屏/服务被停则不会走到这里，也不发通知
            Log.d(TAG, "熄屏守护测试到点，发送测试正常通知")
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (ignored: Throwable) {}
            notifyTestResult()
            releaseWakeLock()
            stopSelf()
            return
        }
        try {
            val s = Settings(this)
            if (!s.screenOffAutoLock) return
            val hid = HidDeviceManager.get(this)
            // 不因 StateFlow 瞬时状态误判而跳过：tapKeys 内部会校验 hidDevice/connectedDevice，
            // 真正断开时发送自然失败，不会误发到别的设备。
            if (s.screenOffLockModeIndex == 1) {
                performFollowButtonLock(s, hid)
            } else {
                sendWinLockWithRetry(hid) // Win+L + 700ms 后补发一次
                Log.d(TAG, "已发送 Win+L 自动锁屏")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "自动锁屏失败", e)
        } finally {
            // 各分支内部已按需申请更长的限时锁，这里只平稳释放倒计时锁
            releaseWakeLock()
        }
    }

    /** 跟随主页「锁屏」按钮：动作与 MainActivity.doLock 四种方式完全一致 */
    private fun performFollowButtonLock(s: Settings, hid: HidDeviceManager) {
        when (s.hideAction) {
            0 -> sendWinLockWithRetry(hid) // Win+L + 700ms 后补发一次
            1 -> {
                hid.tapKeys(KeyMap.MOD_LGUI, 0x07) // Win+D
                // 9.6.27：覆盖 30ms 松开报告，避免熄屏 Doze 冻结导致按键卡住
                acquireWakeLock(3_000L)
                handler.postDelayed({ releaseWakeLock() }, 1_000L)
            }
            2 -> {
                hid.tapKeys(KeyMap.MOD_LGUI, 0x07) // 先显示桌面
                val delay = s.lockDelayMs.toLong()
                acquireWakeLock(delay + 5_000L)
                handler.postDelayed({
                    try {
                        releaseWakeLock()
                        if (s.screenOffAutoLock) {
                            hid.tapKeys(KeyMap.MOD_LGUI, 0x0F) // 再锁屏
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "跟随锁屏按钮(先桌面→再锁屏)失败", e)
                    }
                }, delay)
            }
            else -> {
                val step = s.lockDelayMs.toLong().coerceAtLeast(100L)
                acquireWakeLock(step * 2 + 10_000L)
                hid.tapKeys(KeyMap.MOD_LALT, KeyMap.F4) // 关应用
                handler.postDelayed({
                    try {
                        hid.tapKeys(KeyMap.MOD_LGUI, 0x07)
                    } catch (e: Throwable) {
                        Log.w(TAG, "跟随锁屏按钮(回桌面)失败", e)
                    }
                }, step)
                handler.postDelayed({
                    try {
                        // 9.7.1：唤醒锁必须覆盖 sleepByKeys 排队的三次按下与双帧松开，
                        // 不能在发键前就释放（否则熄屏 Doze 冻结会丢 Win 松开报告，变成 Win+S 搜索）
                        if (s.screenOffAutoLock) hid.sleepByKeys(s.sleepStepMs)
                    } catch (e: Throwable) {
                        Log.w(TAG, "跟随锁屏按钮(睡眠)失败", e)
                    }
                    handler.postDelayed({ releaseWakeLock() }, 3_000L)
                }, step * 2)
            }
        }
        Log.d(TAG, "已按跟随锁屏按钮方式执行：${s.hideActionLabels[s.hideActionIndex]}")
    }

    private fun cancelPending(toast: String?) {
        handler.removeCallbacks(lockRunnable)
        handler.removeCallbacks(retryLockRunnable)
        pending = false
        screenOffAt = 0L
        cancelAlarm()
        releaseWakeLock()
        if (!toast.isNullOrBlank()) {
            try {
                Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun acquireWakeLock(delayMs: Long) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WatchPC:ScreenOffLock")
            }
            // 限时持锁：比倒计时多留 60 秒，防止异常情况下一直唤醒
            wakeLock?.acquire((delayMs + 60_000L).coerceAtLeast(120_000L))
        } catch (e: Throwable) {
            Log.w(TAG, "申请唤醒锁失败", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Throwable) {
            Log.w(TAG, "释放唤醒锁失败", e)
        }
    }

    /** 用户从最近任务划掉前台：后台必须一起结束，不能残留、不能被拉起 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            Log.d(TAG, "前台任务被移除，结束熄屏守护后台")
            // 9.7.1：置位「用户已划掉后台」闸门，阻断 onActivityStopped/连接回调/熄屏广播重新拉起守护，
            // 并让 App 里已排队的延迟 releaseRunnable 断开 HID 连接与注册；此处不做同步 binder 调用。
            App.markTaskCleared()
            // 9.6.11：划掉后台时只做最小同步清理（停闹钟/定时器/广播/通知/服务），
            // 不在此处调用 HidDeviceManager.release()：它会回调连接监听重入 sync，
            // 且 unregisterApp/closeProfileProxy 与系统强制移除任务竞态，反而留下死 binder
            // 让下次点图标卡在启动画面。HID 注销交给 App.onActivityStopped 的延迟释放与冷启动自愈。
            cleanup()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } catch (e: Throwable) {
            Log.w(TAG, "onTaskRemoved 清理失败", e)
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun cleanup() {
        cancelPending(null)
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacksAndMessages(null)
        stopHandler.removeCallbacksAndMessages(null)
        if (registered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (e: Throwable) {
                Log.w(TAG, "注销熄屏广播失败", e)
            }
            registered = false
        }
    }

    override fun onDestroy() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Throwable) {
            Log.w(TAG, "移除前台通知失败", e)
        }
        cleanup()
        testMode = false
        testCounting = false
        testPaused = false
        testRemainSec = -1
        screenOffByBroadcast = false
        testWaitStartMs = 0L
        standbyMode = false
        // 9.6.13：亮屏结束守护时不注销 HID（电脑可能仍连着，用户还要继续用）；
        // HID 注销只由「断连」或「划掉后台/退后台未连电脑」触发。
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ScreenOffLock"
        private const val CHANNEL_ID = "screen_off_lock_guard"
        private const val NOTIFICATION_ID = 20260907
        private const val ACTION_FIRE_LOCK = "com.watchpcremote.ACTION_SCREEN_OFF_FIRE_LOCK"
        private const val ACTION_TEST = "com.watchpcremote.ACTION_SCREEN_OFF_GUARD_TEST"
        private const val ACTION_STANDBY = "com.watchpcremote.ACTION_SCREEN_OFF_STANDBY"
        private const val TEST_RESULT_NOTIFICATION_ID = 20260908
        /** 9.6.25：测试固定 20 秒；9.7.2：等待熄屏最长放宽到 3 分钟，中途亮屏可重新熄屏继续测 */
        private const val TEST_DELAY_MS = 20_000L
        private const val TEST_WAIT_TIMEOUT_MS = 180_000L
        /** 9.6.24：测试模式标记(进程内有效)，确保到点只提示、不发送任何锁屏键 */
        @Volatile
        var testMode = false
        /** 9.6.25：测试是否已进入熄屏后的 20 秒倒计时 */
        @Volatile
        var testCounting = false
        /** 9.6.25：等待用户熄屏的起点时间 */
        var testWaitStartMs = 0L
        /** 9.7.2：测试中途亮屏后退回等待，通知提示「测试已暂停，请重新熄屏」 */
        @Volatile
        var testPaused = false
        /** 9.6.26：是否处于亮屏轻量待命（仅通知，无唤醒锁/闹钟/轮询） */
        @Volatile
        var standbyMode = false
        /** 断连宽限：与 sync 一致，避免熄屏瞬间蓝牙波动误杀守护，超时后服务自行退出 */
        private const val DISCONNECT_GRACE_MS = 15_000L
        private val stopHandler = Handler(Looper.getMainLooper())

        /**
         * 9.6.26：开关开 + 已连接电脑时启动守护（亮屏也可以，进入轻量待命仅显示通知，
         * 熄屏才启动倒计时/闹钟/唤醒锁/轮询）；未连电脑绝不启动，不占后台不耗电。
         * 进前台不再 stopService，整个连接周期只启停一次，避免反复启停与启动事务竞态卡图标页。
         */
        fun start(context: Context) {
            try {
                // 9.7.1：用户已划掉后台，禁止任何路径重新拉起前台服务
                if (App.isTaskCleared()) return
                // 9.6.25：测试进行中不让真实守护抢占，避免重置测试倒计时或误发锁屏键
                if (testMode) return
                if (!Settings(context).screenOffAutoLock) return
                if (!HidDeviceManager.get(context).verifyConnection()) {
                    Log.d(TAG, "未连接电脑，不启动守护")
                    return
                }
                // 已在轻量待命且屏幕仍亮时不重复 startForeground
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (standbyMode && pm?.isScreenOn != false) return
                stopHandler.removeCallbacksAndMessages(null)
                context.startService(Intent(context, ScreenOffLockService::class.java))
            } catch (e: Throwable) {
                Log.w(TAG, "启动熄屏守护失败", e)
            }
        }

        /** 9.6.26：亮屏时转轻量待命（停倒计时/闹钟/唤醒锁/轮询，保留「后台运行中」通知） */
        fun standby(context: Context) {
            try {
                if (App.isTaskCleared()) return
                if (testMode) return
                if (standbyMode) return
                if (!Settings(context).screenOffAutoLock ||
                    !HidDeviceManager.get(context).verifyConnection()
                ) {
                    stop(context)
                    return
                }
                context.startService(
                    Intent(context, ScreenOffLockService::class.java).setAction(ACTION_STANDBY)
                )
            } catch (e: Throwable) {
                Log.w(TAG, "转为亮屏待命失败", e)
            }
        }

        /** 9.6.25：锁屏设置页「熄屏守护测试」入口，等待熄屏后固定 20 秒，只发通知不发锁屏键 */
        fun startTest(context: Context) {
            try {
                testMode = true
                testCounting = false
                testPaused = false
                testWaitStartMs = SystemClock.elapsedRealtime()
                stopHandler.removeCallbacksAndMessages(null)
                context.startService(Intent(context, ScreenOffLockService::class.java).setAction(ACTION_TEST))
            } catch (e: Throwable) {
                testMode = false
                testCounting = false
                testPaused = false
                Log.w(TAG, "启动熄屏守护测试失败", e)
            }
        }

        /** 9.6.13：连接/开关变化只负责「不该有守护时立刻停」，不再主动拉起服务 */
        fun sync(context: Context) {
            try {
                // 9.6.25：测试模式独立运行，不因开关/连接变化被真实守护同步逻辑停掉
                if (testMode) return
                val s = Settings(context)
                val hid = HidDeviceManager.get(context)
                val connected = s.screenOffAutoLock && hid.verifyConnection()
                if (connected) return
                if (!s.screenOffAutoLock || hid.hasConfirmedDisconnect()) {
                    Log.d(TAG, "确认断连或开关关闭，停止熄屏守护")
                    stop(context)
                } else {
                    stopHandler.removeCallbacksAndMessages(null)
                    stopHandler.postDelayed({
                        try {
                            val cur = Settings(context)
                            val stillConnected = cur.screenOffAutoLock &&
                                HidDeviceManager.get(context).verifyConnection()
                            if (!stillConnected) stop(context)
                        } catch (e: Throwable) {
                            Log.w(TAG, "延迟停止守护检查失败", e)
                        }
                    }, DISCONNECT_GRACE_MS)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "同步熄屏守护状态失败", e)
            }
        }

        /** 关闭功能、彻底退出、亮屏时立即停止后台守护；force=true 用于用户显式关开关/恢复默认/退出 */
        fun stop(context: Context, force: Boolean = false) {
            try {
                // 9.6.27：测试进行中屏蔽外部 stop（断连/开关抖动/延迟停止），
                // 避免「刚熄屏一两秒测试服务就没了」；只有用户显式操作才允许强停。
                if (testMode && !force) {
                    Log.d(TAG, "测试进行中，忽略外部停止熄屏守护")
                    return
                }
                stopHandler.removeCallbacksAndMessages(null)
                context.stopService(Intent(context, ScreenOffLockService::class.java))
            } catch (e: Throwable) {
                Log.w(TAG, "停止熄屏守护失败", e)
            }
        }
    }
}

/**
 * 9.6.13：进程级熄屏/亮屏监听（注册在 Application 上，不随 Activity 销毁）。
 * 只在熄屏时拉起守护前台服务，亮屏立即结束，避免前台通知与唤醒锁常驻到亮屏期间，
 * 导致「熄屏后点亮再打开应用卡在黑屏/启动页」。
 */
class ScreenOffReceiver : BroadcastReceiver() {
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action != Intent.ACTION_SCREEN_OFF && action != Intent.ACTION_SCREEN_ON) return
        // 9.6.17：广播回调中绝不直接同步调用 startService/stopService。
        // 权限弹窗、系统启动事务、熄屏/亮屏同时发生时，同步 binder 调用会与 AMS 事务竞态，
        // 导致下次点图标一直卡在系统启动画面。把服务启停推迟到广播处理完之后再执行。
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({
            try {
                // 9.7.1：用户已划掉后台，熄屏/亮屏都不得再把守护服务拉起来
                if (App.isTaskCleared()) return@postDelayed
                when (action) {
                    Intent.ACTION_SCREEN_OFF -> ScreenOffLockService.start(ctx)
                    Intent.ACTION_SCREEN_ON -> ScreenOffLockService.standby(ctx)
                }
            } catch (e: Throwable) {
                Log.w("ScreenOffReceiver", "延迟处理熄屏/亮屏守护失败", e)
            }
        }, 600L)
    }
}
