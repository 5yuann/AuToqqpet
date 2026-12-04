package io.github.juwanhwang.autoqqpet.optimizer.rank

import io.github.juwanhwang.autoqqpet.optimizer.Snapshot
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 冲榜驱动：把「该不该开工」和「状态落盘」接起来。
 *
 * 三层分工：[RankPushCore] 算规则，[RankBridge] 从目录里选条目，本类只管两件事——
 * 1. 卡分模式在开工时刻之前不派任何活。提前开工会把结算拽到周一 0:00 之前，卡分当场作废，
 *    所以到点之前只能等，而且等待要分段：一次睡到点会错过中途的照顾，体力掉下去同样开不了工。
 * 2. 每个分支的结论落盘。进程被杀、被系统回收后重启能接着跑，不会把同一周的卡分重复做一遍。
 *
 * 不碰网络、不发包；判定全部交给 [RankBridge] 与 [RankFlow]。
 */
class RankPushDriver(
    private val load: () -> RankPushState,
    private val save: (RankPushState) -> Unit,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** 等点期间单次最长睡眠：十分钟醒一次，够中途补体力，也不会把开工时刻睡过去。 */
    private val waitSliceMs = 10 * 60_000L

    fun step(
        cfg: RankPushConfig,
        wantRun: Boolean,
        mode: RankMode,
        snap: Snapshot,
        serverCount: Int?,
        staminaFloor: Int,
        cleanFloor: Int,
        goal: RankGoal = RankGoal.STUDY,
    ): RankOutcome {
        val nowMs = now()
        var state = load()

        // 开关与状态对齐：设置里关着就以设置为准，落盘的运行态不能自己续命
        if (!wantRun || mode == RankMode.NONE) {
            if (!state.running) return RankOutcome.NotMine
            val stopped = RankFlow.stop(state, "用户关闭冲榜")
            save(stopped)
            log("🏁 冲榜收工：用户关闭")
            return RankOutcome.Stop(stopped, "用户关闭冲榜")
        }

        // 首次开启、换了模式、或换了冲哪个榜：重置会话，计时从现在开始
        if (!state.running || state.mode != mode || state.goal != goal) {
            state = RankFlow.start(mode, nowMs, cfg.capMinutes, goal = goal)
            save(state)
            log("🚩 冲榜开始：${mode.cn}｜${goal.cn}，总时长上限 ${cfg.capMinutes} 分钟")
        }

        // 卡分那一趟按预期早该结算完：按设置转普通冲榜，或直接收工
        if (isCut(state.mode) && state.cutStartedAtMs > 0 &&
            nowMs >= state.cutStartedAtMs + state.cutDurationMin * 60_000L
        ) {
            state = RankFlow.afterCut(state, cfg, nowMs)
            save(state)
            log(if (state.running) "✅ 卡分这一趟已完成，转普通冲榜" else "🏁 卡分完成，收工：${state.stoppedReason}")
            if (!state.running) return RankOutcome.Stop(state, state.stoppedReason)
        }

        // 卡分还没到开工时刻：这一轮只等，不派活
        val plan = if (isCut(state.mode)) RankMath.cutPlan(LocalDateTime.now(), state.mode, cfg) else null
        if (plan != null && state.cutWeekKey != plan.weekKey) {
            val wakeMs = RankMath.wakeAtForCut(plan)
            if (nowMs < wakeMs) {
                val until = minOf(wakeMs, nowMs + waitSliceMs)
                return RankOutcome.Waiting(until, "卡分等点：${plan.start} 开工（${plan.weekKey}）")
            }
        }

        val out = RankBridge.evaluate(state, cfg, snap, nowMs, serverCount, staminaFloor, cleanFloor)

        when (out) {
            is RankOutcome.Task -> {
                if (isCut(state.mode) && plan != null && state.cutWeekKey != plan.weekKey) {
                    val mondayMs = plan.monday.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    val crosses = RankMath.cutCrossesMidnight(nowMs, out.pick.durationMin, mondayMs)
                    save(
                        state.copy(
                            cutWeekKey = plan.weekKey,
                            cutStartedAtMs = nowMs,
                            cutDurationMin = out.pick.durationMin,
                        )
                    )
                    log(
                        "⏱ 卡分发令：${out.pick.name} ${out.pick.durationMin} 分钟，" +
                            if (crosses) "结算跨过周一 0:00" else "⚠ 结算没跨过周一 0:00，这趟卡分无效"
                    )
                }
            }
            is RankOutcome.Stop -> {
                save(out.state)
                log("🏁 冲榜收工：${out.why}")
            }
            is RankOutcome.Care, is RankOutcome.Waiting, RankOutcome.NotMine -> Unit
        }
        return out
    }

    private fun isCut(m: RankMode) = m == RankMode.WORK_CUT || m == RankMode.STUDY_CUT
}
