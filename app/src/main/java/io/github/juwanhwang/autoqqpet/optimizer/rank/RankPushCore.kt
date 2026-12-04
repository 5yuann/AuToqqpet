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

    /**
     * 唤醒提前量（秒）。只提前**醒来待命**，绝不提前开工：
     * 提前开工会把结算时刻拽到周一 0:00 之前，卡分当场失效。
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
    val active: Boolean = false,
    val startedAtMs: Long = 0L,
    val accumulatedMin: Int = 0,
    /** 最近一次卡分归属的周（ISO week key，如 2026-W49）；已执行过就不再重复排。 */
    val cutWeekKey: String = "",
    /** 卡分任务已发出开工命令的时刻（用于校验结算是否真的跨过周一 0:00）。 */
    val cutStartedAtMs: Long = 0L,
    val cutDurationMin: Int = 0,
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
        put("active", active)
        put("startedAtMs", startedAtMs)
        put("accumulatedMin", accumulatedMin)
        put("cutWeekKey", cutWeekKey)
        put("cutStartedAtMs", cutStartedAtMs)
        put("cutDurationMin", cutDurationMin)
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
                active = o.optBoolean("active", false),
                startedAtMs = o.optLong("startedAtMs", 0L),
                accumulatedMin = o.optInt("accumulatedMin", 0),
                cutWeekKey = o.optString("cutWeekKey", ""),
                cutStartedAtMs = o.optLong("cutStartedAtMs", 0L),
                cutDurationMin = o.optInt("cutDurationMin", 0),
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

    /** 下一个周一 0:00（严格在当前时刻之后）。 */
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
     * 本期卡分的开工时刻：**以用户配置的周日时刻为准**（默认 20:00 / 21:45），
     * 只受一条硬约束——`开工 + 时长` 必须 ≥ 周一 0:00，否则这一趟结算落在 0 点之前，卡分当场作废。
     *
     * 用户把时长改短、又没动时刻时，开工时刻会**自动顺延**到 `周一 0:00 − 时长`（宁晚不早），
     * 并返回 [CutPlan.mismatch] = true 由界面提示。开工时刻被填到周一 0:00 之后的，按 0:00 算。
     *
     * 已经错过本周窗口（开工时刻不在未来）时返回 null —— 宁可不做，也不迟开一趟把卡分做成普通任务。
     */
    fun cutPlan(now: LocalDateTime, mode: RankMode, cfg: RankPushConfig): CutPlan? {
        if (mode != RankMode.WORK_CUT && mode != RankMode.STUDY_CUT) return null
        val durMin = cfg.cutMinutes(mode)
        if (durMin <= 0) return null
        val monday = nextMondayMidnight(now)
        // 用户设的“周日几点”，对应本期这个周一的前一天；填到周一 0:00 之后的一律按 0:00 算
        val configured = monday.toLocalDate().minusDays(1)
            .atStartOfDay().plusMinutes(cfg.cutStartMin(mode).toLong())
        val wanted = if (configured.isAfter(monday)) monday else configured
        // 硬约束：开工 + 时长必须跨过周一 0:00；不够长就顺延到刚好能跨过的时刻
        val needed = monday.minusMinutes(durMin.toLong())
        val start = if (wanted.isBefore(needed)) needed else wanted
        if (!start.isAfter(now)) return null
        return CutPlan(
            start = start,
            monday = monday,
            durationMin = durMin,
            weekKey = weekKey(monday),
            mismatch = start != wanted,
        )
    }

    /**
     * 发出开工命令后的跨零点校验：结算时刻（开工 + 时长）必须 ≥ 周一 0:00。
     * 提前几十秒发起来是安全区，提前几分钟就会把卡分做废，所以这一条要在日志里落实。
     */
    fun cutCrossesMidnight(cutStartedAtMs: Long, durationMin: Int, mondayMidnightMs: Long): Boolean =
        cutStartedAtMs + durationMin * 60_000L >= mondayMidnightMs

    /** 卡分唤醒时间：提前 [RankRules.WAKE_LEAD_SEC] 秒醒来待命（只醒来，不开工）。 */
    fun wakeAtForCut(plan: CutPlan): Long =
        plan.start.toLocalDateTimeMs() - RankRules.WAKE_LEAD_SEC * 1000L

    private fun LocalDateTime.toLocalDateTimeMs(): Long =
        atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
}

data class CutPlan(
    val start: LocalDateTime,
    val monday: LocalDateTime,
    val durationMin: Int,
    val weekKey: String,
    /** 配置的周日时刻与“周一 0:00 − 时长”不一致（用户改了其中一个）。 */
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
        )
    }

    fun start(mode: RankMode, nowMs: Long, capMinutes: Int, cutPlan: CutPlan? = null): RankPushState =
        RankPushState(
            mode = mode,
            active = true,
            startedAtMs = nowMs,
            accumulatedMin = 0,
            capMinutes = capMinutes,
            cutWeekKey = cutPlan?.weekKey ?: "",
            cutStartedAtMs = 0L,
            cutDurationMin = cutPlan?.durationMin ?: 0,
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
