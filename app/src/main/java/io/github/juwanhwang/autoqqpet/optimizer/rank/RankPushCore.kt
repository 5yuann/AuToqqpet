package io.github.juwanhwang.autoqqpet.optimizer.rank

import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.temporal.TemporalAdjusters

/** 冲榜模式。 */
enum class RankMode(val cn: String) {
    NONE("未开"),
    WORK_CUT("工分榜卡分"),
    STUDY_CUT("学分榜卡分"),
    NORMAL("立即冲榜");

    companion object {
        fun of(name: String?): RankMode = values().firstOrNull { it.name == name } ?: NONE
    }
}

/** 冲哪个榜。决定普通冲榜去打工还是去上课，以及按什么指标算“收益最高”。 */
enum class RankGoal(val cn: String) {
    WORK("工分榜"),
    STUDY("学分榜");

    companion object {
        /** 兼容大小写与 null；默认学分榜（与旧行为一致）。 */
        fun of(name: String?): RankGoal =
            values().firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: STUDY
    }
}

/**
 * 卡分规则（**社区经验值，非官方协议常量**）。
 * 来源：QQ 频道冲榜帖。工分榜：周日 20:00 开 4 小时打工，结算落在周一 0:00 之后，额外 +156 工分；
 * 学分榜：周日 21:45 开 135 分钟学习，额外 +115 学分。
 * 官方随时可能调整，界面上允许覆盖，常量只作默认值。
 */
object RankRules {
    const val WORK_CUT_START_MIN = 20 * 60
    const val WORK_CUT_MINUTES = 240
    const val WORK_CUT_BONUS = 156

    const val STUDY_CUT_START_MIN = 21 * 60 + 45
    const val STUDY_CUT_MINUTES = 135
    const val STUDY_CUT_BONUS = 115

    /** 默认总时长上限（分钟），避免无人值守跑满一整天。 */
    const val DEFAULT_CAP_MINUTES = 24 * 60

    /** 计分截止：周日 22:00（官方规则：分数计算周期 周一 00:00 ~ 周日 22:00）。 */
    const val SCORING_END_MIN = 22 * 60

    /** 卡分收尾安全边距（分钟）：最后一趟要在 22:00 前结算完，别把尾巴拖进结算期。 */
    const val CUT_SAFE_MIN = 1

    /**
     * 唤醒提前量（秒）。只提前**醒来待命**，绝不提前开工：
     * 提前开工会让最后一趟挤不进计分窗口（窗口周日 22:00 截止）。
     */
    const val WAKE_LEAD_SEC = 90L

    /** 收益衰减边界（分钟）：0–8h 100%，8–12h 25%，12h 以上 10%。 */
    const val DECAY1_MIN = 8 * 60
    const val DECAY2_MIN = 12 * 60
}

/** 收益档位。**只用于提示，不用于停止**。 */
enum class YieldBand(val cn: String, val pct: Int) {
    FULL("100%", 100),
    BAND25("25%", 25),
    BAND10("10%", 10);

    companion object {
        fun of(minutes: Int): YieldBand = when {
            minutes < RankRules.DECAY1_MIN -> FULL
            minutes < RankRules.DECAY2_MIN -> BAND25
            else -> BAND10
        }
    }
}

/** 用户可覆盖的卡分参数（设置里改，默认取 [RankRules]）。 */
data class RankPushConfig(
    val workCutStartMin: Int = RankRules.WORK_CUT_START_MIN,
    val workCutMinutes: Int = RankRules.WORK_CUT_MINUTES,
    val studyCutStartMin: Int = RankRules.STUDY_CUT_START_MIN,
    val studyCutMinutes: Int = RankRules.STUDY_CUT_MINUTES,
    val capMinutes: Int = RankRules.DEFAULT_CAP_MINUTES,
    /** 卡分完成后自动转普通冲榜继续跑。 */
    val continueAfterCut: Boolean = true,
) {
    fun cutStartMin(mode: RankMode): Int = if (mode == RankMode.STUDY_CUT) studyCutStartMin else workCutStartMin
    fun cutMinutes(mode: RankMode): Int = if (mode == RankMode.STUDY_CUT) studyCutMinutes else workCutMinutes
}

/**
 * 冲榜状态。持久化为一行 JSON（见 [RankPushStore]）。
 *
 * [startedAtMs] 是整个冲榜会话的开始时刻（不是单趟任务），累计分钟数按它算总时长；
 * [accumulatedMin] 是已结算的累计分钟，两者取大作为 UI 展示值。
 */
data class RankPushState(
    val mode: RankMode = RankMode.NONE,
    /** 冲哪个榜；卡分模式下会被 mode 强制覆盖。 */
    val goal: RankGoal = RankGoal.STUDY,
    val active: Boolean = false,
    val startedAtMs: Long = 0L,
    val accumulatedMin: Int = 0,
    /** 最近一次卡分归属的周（ISO week key，如 2026-W49）；已执行过就不再重复排。 */
    val cutWeekKey: String = "",
    /** 卡分任务已发出开工命令的时刻（用于校验结算是否真的跨过周一 0:00）。 */
    val cutStartedAtMs: Long = 0L,
    val cutDurationMin: Int = 0,
    /** 刚刚发出这一趟的结算是否跨过周一 0:00；只有 true 才能收工转普通冲榜。 */
    val cutCrossed: Boolean = false,
    val capMinutes: Int = RankRules.DEFAULT_CAP_MINUTES,
    val stoppedReason: String = "",
) {
    val running: Boolean get() = active && mode != RankMode.NONE

    /** 已跑分钟（会话开始至今，与已结算分钟取大）。 */
    fun elapsedMin(nowMs: Long): Int {
        val live = if (startedAtMs > 0 && nowMs > startedAtMs) ((nowMs - startedAtMs) / 60_000L).toInt() else 0
        return maxOf(accumulatedMin, live)
    }

    fun band(nowMs: Long): YieldBand = YieldBand.of(elapsedMin(nowMs))

    fun encode(): String = JSONObject().apply {
        put("mode", mode.name)
        put("goal", goal.name)
        put("active", active)
        put("startedAtMs", startedAtMs)
        put("accumulatedMin", accumulatedMin)
        put("cutWeekKey", cutWeekKey)
        put("cutStartedAtMs", cutStartedAtMs)
        put("cutDurationMin", cutDurationMin)
        put("cutCrossed", cutCrossed)
        put("capMinutes", capMinutes)
        put("stoppedReason", stoppedReason)
    }.toString()

    companion object {
        val IDLE = RankPushState()

        /** 解析：坏数据一律退回 IDLE，绝不崩。 */
        fun decode(text: String?): RankPushState {
            if (text.isNullOrBlank()) return IDLE
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return IDLE
            return RankPushState(
                mode = RankMode.of(o.optString("mode")),
                goal = RankGoal.of(o.optString("goal")),
                active = o.optBoolean("active", false),
                startedAtMs = o.optLong("startedAtMs", 0L),
                accumulatedMin = o.optInt("accumulatedMin", 0),
                cutWeekKey = o.optString("cutWeekKey", ""),
                cutStartedAtMs = o.optLong("cutStartedAtMs", 0L),
                cutDurationMin = o.optInt("cutDurationMin", 0),
                cutCrossed = o.optBoolean("cutCrossed", false),
                capMinutes = o.optInt("capMinutes", RankRules.DEFAULT_CAP_MINUTES),
                stoppedReason = o.optString("stoppedReason", ""),
            )
        }
    }
}

/**
 * 卡分的时刻计算。**纯函数，无副作用**（单测直接调）。
 *
 * 核心关系：卡分的本质是让「开工时刻 + 时长」越过周一 0:00，所以开工时刻不该手写 20:00，
 * 而应该从“下周一 0:00 减时长”推出来——这正好解释了 20:00+4h 与 21:45+135min 为何都刚好落在 0 点整。
 * 手写时刻一旦被改成与时长不匹配的值，卡分就只是普通的一次学工。
 */
object RankMath {

    /** 下一个计分截止：本周日 22:00（已过则下周日）。官方：分数计算周期 周一 00:00 ~ 周日 22:00。 */
    fun nextScoringEnd(now: LocalDateTime): LocalDateTime {
        var end = now.toLocalDate()
            .with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
            .atTime(RankRules.SCORING_END_MIN / 60, RankRules.SCORING_END_MIN % 60)
        if (!end.isAfter(now)) end = end.plusWeeks(1)
        return end
    }

    /**
     * 当前是否在本期计分窗口内（周一 00:00 ~ 周日 22:00）。
     * 周日 22:00 之后到周一 0:00 是结算期尾巴，跑的任务算不进本期。
     */
    fun inScoringWindow(now: LocalDateTime): Boolean =
        now.dayOfWeek != DayOfWeek.SUNDAY ||
            now.toLocalTime() < java.time.LocalTime.of(RankRules.SCORING_END_MIN / 60, RankRules.SCORING_END_MIN % 60)

    /** 下一个周一 0:00（只用于“结算期结束后重新开跑”的等待计算）。 */
    fun nextMondayMidnight(now: LocalDateTime): LocalDateTime {
        var m = now.toLocalDate()
            .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
            .atStartOfDay()
        if (!m.isAfter(now)) m = m.plusWeeks(1)
        return m
    }

    /** ISO 周标识，如 `2026-W49`；同一周内重复排卡分靠它去重。 */
    fun weekKey(monday: LocalDateTime): String {
        val d = monday.toLocalDate()
        val iso = d.get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear())
        val year = d.get(java.time.temporal.WeekFields.ISO.weekBasedYear())
        return String.format("%04d-W%02d", year, iso)
    }

    /**
     * 本期卡分的开工与截止：
     * - 截止 = **下周一 0:00**（帖子实测：跨过 0 点结算，额外 +156 工分 / +115 学分）
     * - 开工 = 用户设的周日时刻（默认 20:00 / 21:45）
     * - 已过开工时刻但还没到 0 点：直接用 [now] 开跑，把剩下时间跑满
     * - 已经过了 0 点：返回 null（本期窗口关了）
     *
     * 官方公告写的是 22:00 截止计分，但社区实测是“跨 0 点结算多拿分”，两套说法并存。
     * 用户选了按实测走，这里就以 0 点为准。
     */
    fun cutPlan(now: LocalDateTime, mode: RankMode, cfg: RankPushConfig): CutPlan? {
        if (mode != RankMode.WORK_CUT && mode != RankMode.STUDY_CUT) return null
        val durMin = cfg.cutMinutes(mode)
        if (durMin <= 0) return null
        val monday = nextMondayMidnight(now)
        if (!monday.isAfter(now)) return null
        // 用户设的“周日几点”，对应这个周一的前一天
        val configured = monday.toLocalDate().minusDays(1)
            .atStartOfDay().plusMinutes(cfg.cutStartMin(mode).toLong())
        val start = if (configured.isBefore(now)) now else configured
        return CutPlan(
            start = start,
            monday = monday,
            durationMin = durMin,
            weekKey = weekKey(monday),
            mismatch = false,
        )
    }

    /**
     * 这一趟能不能跨过周一 0:00：开工 + 时长 ≥ 0 点。
     * 跨过了才能拿到帖子说的额外分，差几十秒也不行。
     */
    fun cutCrossesMidnight(cutStartedAtMs: Long, durationMin: Int, mondayMidnightMs: Long): Boolean =
        cutStartedAtMs + durationMin * 60_000L >= mondayMidnightMs

    /** 旧名兼容：语义与 [cutCrossesMidnight] 一致。 */
    fun cutSettlesBefore(nowMs: Long, durationMin: Int, deadlineMs: Long): Boolean =
        cutCrossesMidnight(nowMs, durationMin, deadlineMs)

    /** 卡分唤醒时间：提前 [RankRules.WAKE_LEAD_SEC] 秒醒来待命（只醒来，不开工）。 */
    fun wakeAtForCut(plan: CutPlan): Long =
        plan.start.toLocalDateTimeMs() - RankRules.WAKE_LEAD_SEC * 1000L

    private fun LocalDateTime.toLocalDateTimeMs(): Long =
        atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
}

data class CutPlan(
    val start: LocalDateTime,
    /** 本期计分截止（周日 22:00）。字段名保留 monday 以兼容旧调用方，语义已改。 */
    val monday: LocalDateTime,
    val durationMin: Int,
    val weekKey: String,
    /** 保留字段，当前恒为 false。 */
    val mismatch: Boolean,
)

/**
 * 冲榜不是“无脑循环”，而是一个只有一扇门的开关：
 * 要么放行去做一趟，要么先去照顾，要么停下来。**收益档位永远不是闸门**（见 [YieldBand]）。
 */
sealed interface RankGate {
    /** 没在冲榜，交回原有模式。 */
    data object Idle : RankGate

    /** 放行：可以发开工命令。 */
    data object Ready : RankGate

    /** 体力/清洁不达标，先照顾再继续（不是停止）。 */
    data class NeedCare(val reason: String) : RankGate

    /** 终止：三种理由之一（用户停、次数耗尽、到上限）。 */
    data class Stop(val reason: String) : RankGate

    /** 卡分还没到点，先等着（不抢跑）。 */
    data class WaitCut(val untilMs: Long) : RankGate
}

/**
 * 冲榜闸门与状态转换。
 *
 * 全部是纯函数：不读时钟、不发包、不碰 Android，单测可以完全覆盖。
 */
object RankFlow {

    /**
     * 当前能不能开工。
     *
     * **停止条件只有三个**：用户手动停、服务端次数耗尽、达到总时长上限。
     * 8h/12h 衰减只影响 [RankPushState.band]，不参与这里的判断。
     */
    fun gate(
        state: RankPushState,
        config: RankPushConfig,
        nowMs: Long,
        serverLeft: Int,
        stamina: Int,
        clean: Int,
        staminaFloor: Int,
        cleanFloor: Int,
        hasCandidate: Boolean,
    ): RankGate {
        if (!state.running) return RankGate.Idle

        val cap = if (state.capMinutes > 0) state.capMinutes else config.capMinutes
        val elapsed = state.elapsedMin(nowMs)
        if (cap > 0 && elapsed >= cap) return RankGate.Stop("已达到总时长上限 $cap 分钟")

        // 服务端次数：负数表示“读不到”，不据此停（read-only 失败不能当次数耗尽用）
        if (serverLeft == 0) return RankGate.Stop("服务端次数已耗尽")

        if (!hasCandidate) return RankGate.Stop("学工目录里没有可做的条目")

        if (stamina < staminaFloor) return RankGate.NeedCare("体力 $stamina 低于地板 $staminaFloor")
        if (clean < cleanFloor) return RankGate.NeedCare("清洁 $clean 低于地板 $cleanFloor")

        return RankGate.Ready
    }

    /**
     * 卡分任务完成后是否转普通冲榜：
     * 用户开了续挂才转，且没到总时长上限；否则直接停。
     */
    fun afterCut(state: RankPushState, config: RankPushConfig, nowMs: Long): RankPushState {
        if (!config.continueAfterCut) return stop(state, "卡分完成")
        val cap = if (state.capMinutes > 0) state.capMinutes else config.capMinutes
        if (cap > 0 && state.elapsedMin(nowMs) >= cap) return stop(state, "卡分完成且已达总时长上限")
        return state.copy(
            mode = RankMode.NORMAL,
            active = true,
            cutStartedAtMs = 0L,
            cutDurationMin = 0,
            cutCrossed = false,
        )
    }

    fun start(mode: RankMode, nowMs: Long, capMinutes: Int, cutPlan: CutPlan? = null, goal: RankGoal = RankGoal.STUDY): RankPushState =
        RankPushState(
            mode = mode,
            goal = when (mode) {
                RankMode.WORK_CUT -> RankGoal.WORK
                RankMode.STUDY_CUT -> RankGoal.STUDY
                else -> goal
            },
            active = true,
            startedAtMs = nowMs,
            accumulatedMin = 0,
            capMinutes = capMinutes,
            cutWeekKey = cutPlan?.weekKey ?: "",
            cutStartedAtMs = 0L,
            cutDurationMin = cutPlan?.durationMin ?: 0,
            cutCrossed = false,
            stoppedReason = "",
        )

    fun stop(state: RankPushState, reason: String): RankPushState =
        state.copy(active = false, mode = RankMode.NONE, stoppedReason = reason)

    /** 收工一趟后累计分钟（不把失败的一趟算进去）。 */
    fun addMinutes(state: RankPushState, minutes: Int): RankPushState {
        if (minutes <= 0) return state
        return state.copy(accumulatedMin = state.accumulatedMin + minutes)
    }
}
