package io.github.juwanhwang.autoqqpet.optimizer.rank

import io.github.juwanhwang.autoqqpet.pet.SceneEconomics
import io.github.juwanhwang.autoqqpet.pet.SceneOption

/**
 * 从课程/岗位目录里挑一条。
 *
 * 为什么需要它：项目现有的 `TaskManager.learn()` / `work()` 只会“挑最短”或“挑性价比最高”，
 * 而冲榜（尤其卡分）必须**钉住时长**——4 小时 / 135 分钟不是偏好，是算好的跨零点值。
 * 选错档位，卡分就只是普通的一次学工。
 */
object RankPushPicker {

    /** 选中条目。[exact] = 真的命中了目标时长；false 时提示“目录无此档位”。
     *  [shortOfTarget] = 目录里最长一档都短于目标，这一趟跨不过 0:00，卡分必废，调用方应直接不发。 */
    data class Pick(
        val name: String,
        val sub: Long,
        val durationMin: Int,
        val exact: Boolean,
        val shortOfTarget: Boolean = false,
    )

    /** 按目标时长挑：先找完全相等，再找“不小于目标的最小”，最后退到最长可用。 */
    fun pick(candidates: List<SceneOption>, targetMin: Int): Pick? {
        val usable = candidates.filter { it.canDo && it.name.isNotBlank() }
        if (usable.isEmpty()) return null

        val sized = usable.map { it to SceneEconomics.durationMinutes(it.duration) }

        sized.firstOrNull { it.second == targetMin }?.let {
            return Pick(it.first.name, it.first.subEventType, it.second, exact = true)
        }
        sized.filter { it.second >= targetMin }.minByOrNull { it.second }?.let {
            return Pick(it.first.name, it.first.subEventType, it.second, exact = false)
        }
        val longest = sized.maxByOrNull { it.second } ?: return null
        return Pick(longest.first.name, longest.first.subEventType, longest.second, exact = false, shortOfTarget = true)
    }

    /** 普通冲榜：挑最长可用的一档（少切换、少空档，每分钟都是分）。 */
    fun pickLongest(candidates: List<SceneOption>): Pick? {
        val usable = candidates.filter { it.canDo && it.name.isNotBlank() }
        if (usable.isEmpty()) return null
        val best = usable.maxByOrNull { SceneEconomics.durationMinutes(it.duration) } ?: return null
        return Pick(best.name, best.subEventType, SceneEconomics.durationMinutes(best.duration), exact = true)
    }

    /**
     * 普通冲榜：按**每分钟收益最高**挑一档（卡分结束后就一直跑这一档）。
     *
     * [RankGoal.WORK] 按工分/小时（岗位目录的“+N点”）；[RankGoal.STUDY] 先看学分/小时，
     * 目录没给学分就退回属性/小时（上课的主产出本来就是属性）。同收益时挑时长更长的，少切换。
     */
    fun pickBestRate(candidates: List<SceneOption>, goal: RankGoal): Pick? {
        val usable = candidates.filter { it.canDo && it.name.isNotBlank() }
        if (usable.isEmpty()) return null
        data class Row(val o: SceneOption, val dur: Int, val rate: Double)
        val rows = usable.map { o ->
            val dur = SceneEconomics.durationMinutes(o.duration).coerceAtLeast(1)
            val rate = when (goal) {
                RankGoal.WORK -> SceneEconomics.pointsOf(o.extra, o.reward) * 60.0 / dur
                RankGoal.STUDY -> {
                    val credit = SceneEconomics.creditsOf(o.reward, o.extra, o.description)
                    if (credit > 0) credit * 60.0 / dur
                    else SceneEconomics.parseCourse(o).attrGain * 60.0 / dur
                }
            }
            Row(o, dur, rate)
        }
        val best = rows.sortedWith(compareByDescending<Row> { it.rate }.thenByDescending { it.dur }).first()
        return Pick(best.o.name, best.o.subEventType, best.dur, exact = true)
    }

    /**
     * 卡分选档：在“能跨过周一 0:00”的档里挑**本趟总分最高**的那一个。
     *
     * [needMin] = 距周一 0:00 还差多少分钟（已含安全边距）。帖子就是这么干的：
     * 周日晚 20:00 选 4 小时打工（+156 工分）、21:45 选 135 分钟学习（+115 学分）。
     * 比的是这一趟的**总量**，不是每分钟收益——跨点奖励不看效率，看跑得够不够长。
     *
     * 没有任何一档能单独跨过时，先挑最长档垫一趟，跑完重算（多趟凑到能跨为止）。
     */
    fun pickBestCrossing(candidates: List<SceneOption>, goal: RankGoal, needMin: Int): Pick? {
        val usable = candidates.filter { it.canDo && it.name.isNotBlank() }
        if (usable.isEmpty()) return null
        val sized = usable.map { it to SceneEconomics.durationMinutes(it.duration) }.filter { it.second > 0 }
        if (sized.isEmpty()) return null
        val pool = sized.filter { it.second >= needMin }.ifEmpty { sized }
        val best = pool.maxWithOrNull(
            compareBy<Pair<SceneOption, Int>> {
                when (goal) {
                    RankGoal.WORK -> SceneEconomics.pointsOf(it.first.extra, it.first.reward)
                    RankGoal.STUDY -> {
                        val c = SceneEconomics.creditsOf(it.first.reward, it.first.extra, it.first.description)
                        if (c > 0) c.toDouble() else SceneEconomics.parseCourse(it.first).attrGain.toDouble()
                    }
                }
            }.thenBy { it.second },
        ) ?: return null
        return Pick(best.first.name, best.first.subEventType, best.second, exact = best.second >= needMin)
    }

    /**
     * 普通冲榜收尾：在截止前跑完的前提下挑收益最高的档。
     * 和 [pickBestRate] 一样按每分钟收益排，只是多一道“装得下”的过滤。
     */
    fun pickBestRateWithin(candidates: List<SceneOption>, goal: RankGoal, remainMin: Int): Pick? {
        val usable = candidates.filter { it.canDo && it.name.isNotBlank() && SceneEconomics.durationMinutes(it.duration) <= remainMin }
        if (usable.isEmpty()) return null
        return pickBestRate(usable, goal)
    }

    /** 目录里能不能做（已过滤 canDo）。 */
    fun hasCandidate(candidates: List<SceneOption>): Boolean =
        candidates.any { it.canDo && it.name.isNotBlank() }
}
