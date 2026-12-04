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

        // 冲哪个榜：卡分模式钉死（工分卡分只打工、学分卡分只上课），其余听用户选的榜。
        // 旧版把 NORMAL 写死成学习，工分榜期也会跑去上课，这里改成跟冲榜目标走。
        val goal = when (state.mode) {
            RankMode.WORK_CUT -> RankGoal.WORK
            RankMode.STUDY_CUT -> RankGoal.STUDY
            else -> state.goal
        }
        val preferStudy = goal == RankGoal.STUDY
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
                val now = java.time.Instant.ofEpochMilli(nowMs)
                    .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
                // 官方规则：计分周期 周一 00:00 ~ 周日 22:00，22:00 后完成的任务不算本期。
                // 所以周日 22:00 之后不要再发活，等到周一 0:00 开下一期。
                // 卡分要跨周一 0:00，不受 22:00 计分窗口限制；普通冲榜才看窗口
                if (!cutMode && !RankMath.inScoringWindow(now)) {
                    val nextOpen = RankMath.nextMondayMidnight(now)
                    return RankOutcome.Waiting(
                        nextOpen.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),
                        "本期已截止（周日 22:00），等周一 0:00 开下一期",
                    )
                }
                val deadline = RankMath.nextScoringEnd(now)
                val remainMin = java.time.Duration.between(now, deadline).toMinutes().toInt()
                val monday = RankMath.nextMondayMidnight(now)
                val toMidnightMin = (java.time.Duration.between(now, monday).toMinutes() + RankRules.CUT_SAFE_MIN)
                    .toInt().coerceAtLeast(1)
                // 实际去哪一边就用哪一边的收益口径排序：主方向没条目回退到另一边时，
                // 还用原榜口径会让所有候选得分全为 0（工分口径去排名课程），
                // 排序退化成“挑最长”，看起来就像没按榜跑。
                val pickGoal = if (kind == Kind.STUDY) RankGoal.STUDY else RankGoal.WORK
                val pick = if (cutMode) {
                    // 卡分：挑一个能跨过周一 0:00 的档，且本趟总分最高（帖子：4 小时打工 / 135 分钟学习）
                    RankPushPicker.pickBestCrossing(pool, goal, toMidnightMin)
                } else {
                    // 普通冲榜：一直跑“每分钟收益最高”的那一档（工分/学分；学分缺失时退属性）。
                    // 临近截止（不到一小时）只挑跑得完的档，别把尾巴拖进结算期。
                    if (remainMin < 60) RankPushPicker.pickBestRateWithin(pool, pickGoal, remainMin)
                    else RankPushPicker.pickBestRate(pool, pickGoal)
                }
                if (pick == null) {
                    val why = if (cutMode) "目录里没有能跨过周一 0:00 的档，卡分收工"
                              else "离本期截止太近，没有能跑完的档"
                    RankOutcome.Stop(RankFlow.stop(state, why), why)
                } else {
                    val band = state.band(nowMs)
                    val why = buildString {
                        append(state.mode.cn)
                        append("｜已跑 ").append(state.elapsedMin(nowMs)).append(" 分钟")
                        append("｜收益档 ").append(band.cn)
                        if (cutMode) {
                            append("｜卡分铺时长：这趟 ").append(pick.durationMin).append(" 分钟")
                            if (!pick.exact) append("（目录无更贴合的档位）")
                        } else {
                            append("｜").append(pickGoal.cn).append("按每分钟收益选档")
                            if (pickGoal != goal) {
                                append("（").append(goal.cn).append("没有可用条目，先按").append(pickGoal.cn).append("跑）")
                            }
                        }
                    }
                    RankOutcome.Task(kind, pick, why)
                }
            }

            is RankGate.WaitCut -> RankOutcome.Waiting(gate.untilMs, "等待卡分时刻")
        }
    }
}
