package io.github.juwanhwang.autoqqpet.optimizer.rank

import io.github.juwanhwang.autoqqpet.optimizer.Kind
import io.github.juwanhwang.autoqqpet.optimizer.Snapshot

/** 冲榜分支的产出。AutoRunner 只管把它翻译成 Decision。 */
sealed interface RankOutcome {
    /** 没开冲榜，交回原有决策（模式、排班、求解器...）。 */
    data object NotMine : RankOutcome

    /** 去做一趟。[kind] 只会是 STUDY 或 WORK。 */
    data class Task(val kind: Kind, val pick: RankPushPicker.Pick, val why: String) : RankOutcome

    /** 先照顾。[kind] = FEED 或 BATH。 */
    data class Care(val kind: Kind, val why: String) : RankOutcome

    /** 收工（三个停止条件之一命中）。[state] 是已落盘的新状态。 */
    data class Stop(val state: RankPushState, val why: String) : RankOutcome

    /** 卡分还没到点，先等着。 */
    data class Waiting(val untilMs: Long, val why: String) : RankOutcome
}

/**
 * 把纯逻辑（[RankFlow]）与目录（[RankPushPicker]）接起来，算出 AutoRunner 该做什么。
 *
 * 这个类**不发包、不读写存储**：状态与配置由调用方传入，避免在决策层产生副作用（否则 dry-run 会改状态）。
 */
object RankBridge {

    fun evaluate(
        state: RankPushState,
        cfg: RankPushConfig,
        snap: Snapshot,
        nowMs: Long,
        serverCount: Int?,
        staminaFloor: Int,
        cleanFloor: Int,
    ): RankOutcome {
        if (!state.running) return RankOutcome.NotMine

        val preferStudy = state.mode == RankMode.STUDY_CUT || state.mode == RankMode.NORMAL
        val courses = snap.rawCourses
        val jobs = snap.rawJobs

        // 主方向没可用条目就换另一边（卡分不能换：卡分钉死了场景）
        val primary = if (preferStudy) courses else jobs
        val secondary = if (preferStudy) jobs else courses
        val primaryOk = RankPushPicker.hasCandidate(primary)
        val secondaryOk = RankPushPicker.hasCandidate(secondary)

        val cutMode = state.mode == RankMode.WORK_CUT || state.mode == RankMode.STUDY_CUT
        val kind = when {
            primaryOk -> if (preferStudy) Kind.STUDY else Kind.WORK
            !cutMode && secondaryOk -> if (preferStudy) Kind.WORK else Kind.STUDY
            else -> if (preferStudy) Kind.STUDY else Kind.WORK
        }
        val pool = if (kind == Kind.STUDY) courses else jobs
        val kindOk = RankPushPicker.hasCandidate(pool)

        val serverLeft = serverCount ?: -1
        val gate = RankFlow.gate(
            state = state, config = cfg, nowMs = nowMs,
            serverLeft = serverLeft,
            stamina = snap.stamina, clean = snap.clean,
            staminaFloor = staminaFloor, cleanFloor = cleanFloor,
            hasCandidate = kindOk,
        )

        return when (gate) {
            RankGate.Idle -> RankOutcome.NotMine

            is RankGate.Stop -> RankOutcome.Stop(RankFlow.stop(state, gate.reason), gate.reason)

            is RankGate.NeedCare -> {
                val careKind = if (snap.stamina < staminaFloor) Kind.FEED else Kind.BATH
                RankOutcome.Care(careKind, gate.reason)
            }

            RankGate.Ready -> {
                val targetMin = when (state.mode) {
                    RankMode.WORK_CUT -> cfg.workCutMinutes
                    RankMode.STUDY_CUT -> cfg.studyCutMinutes
                    else -> 0
                }
                val pick = if (targetMin > 0) RankPushPicker.pick(pool, targetMin)
                else RankPushPicker.pickLongest(pool)
                if (pick == null) {
                    RankOutcome.Stop(RankFlow.stop(state, "目录里没有可用条目"), "目录里没有可用条目")
                } else if (pick.shortOfTarget) {
                    // 最长一档都短于目标：发出去也跨不过 0:00，这趟卡分必废，不如当场收工并说清原因
                    val why = "目录里最长只有 ${pick.durationMin} 分钟，够不到卡分需要的 $targetMin 分钟"
                    RankOutcome.Stop(RankFlow.stop(state, why), why)
                } else {
                    val band = state.band(nowMs)
                    val why = buildString {
                        append(state.mode.cn)
                        append("｜已跑 ").append(state.elapsedMin(nowMs)).append(" 分钟")
                        append("｜收益档 ").append(band.cn)
                        if (targetMin > 0) {
                            append("｜目标 ").append(targetMin).append(" 分钟")
                            if (!pick.exact) append("（目录无此档，取最接近的 ").append(pick.durationMin).append(" 分钟）")
                        }
                    }
                    RankOutcome.Task(kind, pick, why)
                }
            }

            is RankGate.WaitCut -> RankOutcome.Waiting(gate.untilMs, "等待卡分时刻")
        }
    }
}
