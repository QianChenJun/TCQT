package com.owo233.tcqt.features.chat

import com.owo233.tcqt.annotations.RegisterAction
import com.owo233.tcqt.api.Feature
import com.owo233.tcqt.api.Requires
import com.owo233.tcqt.core.config.StreakPlan
import com.owo233.tcqt.core.dexkit.DexKitTask
import com.owo233.tcqt.core.log.Log
import com.owo233.tcqt.core.sync.ModuleScope
import com.owo233.tcqt.host.service.StreakJournal
import com.tencent.mobileqq.qroute.QRoute
import com.tencent.mobileqq.qroute.QRouteApi
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import com.tencent.qqnt.msg.api.IMsgService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.base.BaseMatcher
import java.time.LocalTime

@RegisterAction
object AutoStreak : Feature(
    key = "auto_streak",
    name = "自动续火",
    desc = "每天用绑定账号向所选好友和群发送一次文字。QQ 未运行时当天启动后补发。启用前请先停用 Elaris。",
    uiSection = Section.MESSAGE_ACTIONS,
    requires = Requires(ntOnly = true, host = Requires.Host.QQOnly),
), DexKitTask {
    private val targets by contactPickerOption("targets", "续火对象")
    private val message by stringOption("message", "续火消息", placeholder = "输入 1 至 120 个字符")
    private val time by stringOption("time", "每日发送时间", defaultValue = "00:01", placeholder = "HH:mm")
    private val owner by stringOption("owner", "绑定账号", isHide = true)

    private const val TEXT_FACTORY = "autoStreakTextFactory"

    override fun getQueryMap(): Map<String, BaseMatcher> = mapOf(
        TEXT_FACTORY to FindMethod().apply {
            matcher {
                declaredClass("com.tencent.qqnt.msg.api.IMsgUtilApi")
                name("createTextElement")
                paramTypes("java.lang.String")
                returnType("com.tencent.qqnt.kernel.nativeinterface.MsgElement")
            }
        }
    )

    override fun install() {
        ModuleScope.launchIO(key) {
            // Let QQ restore the account before checking for a missed run.
            delay(60_000L)
            while (isActive && canRun()) {
                val account = owner
                if (account.isNotBlank()) {
                    val plan = StreakPlan.parse(targets, message, time)
                    if (plan.due(account, StreakJournal.account(), LocalTime.now())) runDue(account, plan)
                }
                delay(60_000L - System.currentTimeMillis() % 60_000L)
            }
        }
    }

    private suspend fun runDue(account: String, plan: StreakPlan) {
        val today = StreakJournal.day()
        for (token in plan.tokens) {
            val record = StreakJournal.read(account, token, today)
            val reserved = record.reserve(today, System.currentTimeMillis()) ?: continue
            if (!canRun() || account != owner || plan != StreakPlan.parse(targets, message, time)) return

            val contact = Contact(if (token.startsWith("g:")) 2 else 1, token.drop(2), "")
            val factory = requireMethod(TEXT_FACTORY)
            val api = QRoute.api(factory.declaringClass.asSubclass(QRouteApi::class.java))
            val element = factory.invoke(api, plan.message) as MsgElement
            val service = QRoute.api(IMsgService::class.java)
            val result = CompletableDeferred<Int>()
            if (StreakJournal.day() != today || !plan.due(account, StreakJournal.account(), LocalTime.now())) return

            StreakJournal.write(account, token, reserved)
            if (!canRun() || StreakJournal.account() != account) {
                StreakJournal.write(account, token, record)
                return
            }
            // Only a definitive failure may be retried. Never probe a second sendMsg overload.
            service.sendMsg(contact, arrayListOf(element)) { code, _ -> result.complete(code) }
            val code = withTimeoutOrNull(5_000L) { result.await() }
            val finished = reserved.finish(code, System.currentTimeMillis())
            StreakJournal.write(account, token, finished)
            Log.i("自动续火：${finished.state}，第 ${finished.attempts} 次，返回码 ${code ?: "超时"}")
            delay(900L)
        }
    }
}
