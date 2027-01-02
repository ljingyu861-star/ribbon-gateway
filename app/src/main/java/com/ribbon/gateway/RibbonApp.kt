package com.ribbon.gateway

import android.app.Application
import com.ribbon.gateway.core.RLog
import java.io.File
import kotlinx.coroutines.launch

class RibbonApp : Application() {

    /** 进程级协程作用域：自动续期等要活到进程结束的后台工作用。 */
    val appScope: kotlinx.coroutines.CoroutineScope by lazy {
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        )
    }

    lateinit var pool: com.ribbon.gateway.store.AccountPool
        private set
    lateinit var groups: com.ribbon.gateway.store.RoutingGroupStore
        private set
    lateinit var sticky: com.ribbon.gateway.store.StickySessionStore
        private set
    lateinit var gateway: com.ribbon.gateway.server.GatewayServer
        private set

    override fun onCreate() {
        super.onCreate()
        RLog.attach(File(filesDir, "logs"))
        RLog.i("App", "Ribbon 网关启动")

        // 首次启动自动生成 API Key：空 Key 会被网关当作「不鉴权」放行，
        // 不能让「用户没点过生成 Key」成为默认的无保护状态。显式开启「无 Key 调用」除外。
        runCatching {
            if (!com.ribbon.gateway.data.ApiKeyStore.isNoKey(this)) {
                com.ribbon.gateway.data.ApiKeyStore.getOrCreate(this)
            }
        }.onFailure { RLog.w("App", "初始化 API Key 失败: ${it.message}") }

        pool = com.ribbon.gateway.store.AccountPool.create(filesDir)
        groups = com.ribbon.gateway.store.RoutingGroupStore.create(filesDir)
        sticky = com.ribbon.gateway.store.StickySessionStore.create(filesDir)
        // UiBridge 是 UI 层的兼容入口，必须在任何 UI 调用前赋值
        com.ribbon.gateway.ui.adapter.UiBridge.pool = pool
        // 数据层初始化
        com.ribbon.gateway.data.DailyLogStore.attach(File(filesDir, "stats").also { it.mkdirs() })
        com.ribbon.gateway.data.RoutingGroups.attach(groups)
        com.ribbon.gateway.data.StickySession.attach(sticky)
        com.ribbon.gateway.data.StrategyPrefs.attach(this)
        com.ribbon.gateway.data.DailyLogPrefs.attach(this)
        // sticky 做会话粘性；breakers 用进程级默认实例，UI 账号卡读同一份熔断状态
        val router = com.ribbon.gateway.server.Router(
            pool,
            breakers = com.ribbon.gateway.data.Breakers.default,
            sticky = sticky,
            stickyEnabled = { com.ribbon.gateway.data.StrategyPrefs.stickyEnabled },
        )
        val forwarder = com.ribbon.gateway.server.Forwarder()
        val runtime = com.ribbon.gateway.server.GatewayRuntime()
        // 鉴权与网络参数从偏好注入：key 每次鉴权读最新值；端口/绑定地址重启网关时读最新值
        gateway = com.ribbon.gateway.server.GatewayServer(
            pool, router, forwarder, runtime,
            // 对话路径 401 续期走 AccountStore.renewOne(force=true)，与手动/自动续期同一把锁
            renew = { acc -> com.ribbon.gateway.store.AccountStore.get(this).renewOne(acc, force = true) },
            // 调试接口：开关关着或非本机来源一律 404
            debugEnabled = { com.ribbon.gateway.data.NetworkPrefs.debugApi(this) },
            debugApi = com.ribbon.gateway.server.DebugApi(
                pool, router,
                com.ribbon.gateway.server.DebugApi.Ops(
                    unblock = { acc: com.ribbon.gateway.store.Account -> com.ribbon.gateway.store.AccountStore.get(this).unblockOne(acc) },
                    renew = { acc: com.ribbon.gateway.store.Account, force: Boolean -> com.ribbon.gateway.store.AccountStore.get(this).renewOne(acc, force) },
                    refreshCredits = { acc: com.ribbon.gateway.store.Account -> com.ribbon.gateway.store.AccountStore.get(this).refreshCreditsSuspend(acc, silent = true) },
                    setPriority = { acc: com.ribbon.gateway.store.Account, v: Int -> com.ribbon.gateway.store.AccountStore.get(this).setPriority(acc.provider, acc.uid, v) },
                    setEnabled = { acc: com.ribbon.gateway.store.Account, on: Boolean ->
                        com.ribbon.gateway.store.AccountStore.get(this)
                            .setOneEnabled(acc.provider, acc.uid, on)
                    },
                    remove = { acc: com.ribbon.gateway.store.Account -> com.ribbon.gateway.store.AccountStore.get(this).remove(acc.provider, acc.uid) },
                    logs = { runtime.logs.toList() },
                    requestSummary = { runtime.requestSummary() },
                    // records / failedRecords 都是 addFirst（最新在前），不要再反转；
                    // 成功和失败各取，按时间合并后截断
                    recentRecords = { n ->
                        (runtime.records.take(n) + runtime.failedRecords.take(n))
                            .sortedByDescending { it.atMs }.take(n)
                    },
                ),
                // lambda 在调试请求时才执行（那时 gateway 已赋值）：/v1/debug/state 看真实缓存
                modelGone = { gateway.modelGoneSnapshot() },
            ),
            port = { com.ribbon.gateway.data.NetworkPrefs.port(this) },
            bindAddress = {
                if (com.ribbon.gateway.data.NetworkPrefs.allowLan(this)) "0.0.0.0" else "127.0.0.1"
            },
            apiKey = {
                // 非「无 Key 调用」时保证有 Key（缺失则即时生成），避免空串被当成不鉴权
                com.ribbon.gateway.data.ApiKeyStore.getOrCreate(this)
            },
            modelVisible = { key -> com.ribbon.gateway.data.ModelPrefs.isVisible(this, key) },
        )
        com.ribbon.gateway.GatewayService.attach(runtime, gateway)
        com.ribbon.gateway.GatewayService.attachSticky(sticky)
        // 启动时把已存账号的 knownModels 灌进模型目录：/v1/models 重启后不空表
        runCatching {
            for (acc in pool.all()) {
                if (acc.knownModels.isEmpty()) continue
                com.ribbon.gateway.data.ModelCatalog.mergeIds(
                    acc.provider,
                    acc.knownModels,
                    accountUid = acc.uid,
                )
            }
        }.onFailure { RLog.w("App", "模型目录预热失败: ${it.message}") }
        // 启动自动续期：用进程级作用域，后台/切页面时不中断
        runCatching {
            com.ribbon.gateway.store.AccountStore.get(this)
                .startAutoRenew(appScope)
        }.onFailure { RLog.e("App", "启动自动续期失败", it) }

        // 每日自动落盘：到点写汇总并清日志窗口，进程级作用域轮询
        appScope.launch {
            while (true) {
                runCatching {
                    val ctx = this@RibbonApp
                    if (com.ribbon.gateway.data.DailyLogPrefs.autoCleanOn(ctx)) {
                        val cal = java.util.Calendar.getInstance()
                        val hourNow = cal.get(java.util.Calendar.HOUR_OF_DAY)
                        val today = com.ribbon.gateway.data.DayKey.today()
                        if (hourNow >= com.ribbon.gateway.data.DailyLogPrefs.cleanHour(ctx) &&
                            com.ribbon.gateway.data.DailyLogPrefs.lastCleanDay(ctx) != today
                        ) {
                            if (com.ribbon.gateway.data.DailyLogStore.cleanDetail()) {
                                GatewayService.clearLogs()
                                com.ribbon.gateway.data.DailyLogPrefs.setLastCleanDay(ctx, today)
                                RLog.i("DailyLog", "自动落盘完成 $today")
                            }
                        }
                    }
                }.onFailure { RLog.w("DailyLog", "自动落盘检查失败: ${it.message}") }
                kotlinx.coroutines.delay(60_000L)
            }
        }

        // 恢复保活：悬浮窗按上次开关恢复；保活闹钟独立恢复，不依赖悬浮开关
        runCatching {
            val wantKeepAlive = com.ribbon.gateway.data.KeepAlivePrefs
                .getBool(this, com.ribbon.gateway.data.KeepAlivePrefs.KEY_FLOATING, false)
            if (wantKeepAlive) {
                FloatingService.start(this)
            }
        }.onFailure { RLog.e("App", "恢复保活失败", it) }
        runCatching { ReviveAlarm.restoreIfEnabled(this) }
            .onFailure { RLog.e("App", "恢复保活闹钟失败", it) }

        // 关于「系统强行停止后重开是否自动起网关」：
        // 系统的 force-stop 不会经过我们的 stop()，isUserStopped 不会被置位，
        // 所以重开 App 时 MainActivity 的 start(manual=false) 会把网关自动拉起来。
        // 这是用户期望的行为（强制停止只是为了结束进程，不是「关掉网关」），故意不改。
    }
}
