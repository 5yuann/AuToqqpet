package io.github.juwanhwang.autoqqpet.optimizer.rank

import android.content.SharedPreferences
import io.github.juwanhwang.autoqqpet.store.SettingKeys as K

/**
 * 冲榜状态的持久化。
 *
 * 为什么不用 DailyStore：DailyStore 是**按天**滚动的（进天就重置），而冲榜状态必须跨天、
 * 跨周（周日开、周一零后结算），还要熬过 QQ 被重装/清数据。所以它走设置主存
 * （`autoqqpet_store/settings_json` → QQ 进程 `autoqqpet_settings`），跟排班 JSON 同一套通道。
 *
 * 调用方（AutoRunner）**每轮现读**，不缓存：界面改完下一轮就生效，不依赖重建 runner。
 */
object RankPushStore {

    fun load(sp: SharedPreferences?): RankPushState {
        if (sp == null) return RankPushState.IDLE
        val raw = runCatching { K.string(sp, K.RANK_PUSH_JSON) }.getOrNull()
        return RankPushState.decode(raw)
    }

    fun save(sp: SharedPreferences?, state: RankPushState) {
        if (sp == null) return
        runCatching {
            val ed = sp.edit()
            K.put(ed, K.RANK_PUSH_JSON, state.encode())
            ed.apply()
        }
    }

    /** 配置（上限/续挂/卡分参数）也从设置读，缺失就用 [RankPushConfig] 的默认值。 */
    fun config(sp: SharedPreferences?): RankPushConfig {
        if (sp == null) return RankPushConfig()
        return runCatching {
            RankPushConfig(
                workCutStartMin = K.int(sp, K.RANK_WORK_START_MIN),
                workCutMinutes = K.int(sp, K.RANK_WORK_MIN),
                studyCutStartMin = K.int(sp, K.RANK_STUDY_START_MIN),
                studyCutMinutes = K.int(sp, K.RANK_STUDY_MIN),
                capMinutes = K.int(sp, K.RANK_CAP_MIN),
                continueAfterCut = K.bool(sp, K.RANK_CONTINUE),
            )
        }.getOrElse { RankPushConfig() }
    }
}
