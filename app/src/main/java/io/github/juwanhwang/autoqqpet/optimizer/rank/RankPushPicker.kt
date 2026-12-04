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

    /** 目录里能不能做（已过滤 canDo）。 */
    fun hasCandidate(candidates: List<SceneOption>): Boolean =
        candidates.any { it.canDo && it.name.isNotBlank() }
}
