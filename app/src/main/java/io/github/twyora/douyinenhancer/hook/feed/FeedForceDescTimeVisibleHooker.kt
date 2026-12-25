package io.github.twyora.douyinenhancer.hook.feed

import com.highcapable.yukihookapi.extension.kavaref.intercept
import com.highcapable.yukihookapi.hook.core.YukiHookCreator
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.hook.DouyinBaseHooker
import io.github.twyora.douyinenhancer.hook.HookOnMainProcess
import io.github.twyora.douyinenhancer.utils.CityCodeMap
import io.github.twyora.douyinenhancer.utils.Reflect.Field
import io.github.twyora.douyinenhancer.utils.Reflect.getFieldOrNull
import io.github.twyora.douyinenhancer.utils.Reflect.resolveMethod
import io.github.twyora.douyinenhancer.utils.Reflect.setFieldQuietly

/**
 * This hook keeps description time visible in the feed, and enriches the publish
 * region from the Aweme's 6-digit city code into "省 市" (municipalities shown directly).
 *
 * Uses the built-in [CityCodeMap] table only. The table value is already the final
 * display text ("湖北 武汉" / "北京"), so it is written as-is to Aweme.ipAttribution
 * without re-prepending the province (which caused "省 省 市" before).
 */
@HookOnMainProcess
object FeedForceDescTimeVisibleHooker : DouyinBaseHooker() {
    private val TAG = this::class.simpleName

    override fun onHook() {
        if (!ConfigManager.feed.forceDescTimeVisible.value) {
            YLog.info("$TAG: force description time visible is disabled, skipping hook")
            return
        }

        installForceDescTimeVisibleHook().onFailure { throwable ->
            YLog.error("$TAG: failed to install force description time visible hook", throwable)
        }
    }

    private fun installForceDescTimeVisibleHook(): Result<YukiHookCreator.MemberHooker<*>.Handle> = runCatching {
        requireNotNull(
            douyin.feedBellowDescTimeComponentRegister.selfClass
        ) {
            "selfClass is null"
        }.resolveMethod(
            douyin.feedBellowDescTimeComponentRegister.shouldBind()
        ).intercept {
            // Enrich publish region: QModel (VideoItemParams) -> mAweme -> city -> "省 市"
            applyPublishRegion(args.firstOrNull())

            val visible = proceed<Boolean>()

            if (visible != true) {
                YLog.info("$TAG: forcing description time component visible")
                true
            } else {
                visible
            }
        }.apply {
            onCallbackFailure { _, throwable ->
                YLog.error("$TAG: failed to force description time visibility", throwable)
            }
        }
    }

    /** Write the built-in "省 市" (or direct municipality name) to Aweme.ipAttribution. */
    private fun applyPublishRegion(qModel: Any?) {
        if (qModel == null) return
        runCatching {
            val aweme = qModel.getFieldOrNull<Any>(Field("mAweme")) ?: return
            if (douyin.aweme.selfClass?.isInstance(aweme) != true) return

            val cityCode = aweme.getFieldOrNull<String>(douyin.aweme.city) ?: return
            val region = CityCodeMap.formatRegion(cityCode) ?: return
            val current = aweme.getFieldOrNull<String>(douyin.aweme.ipAttribution)

            if (current == region) return

            aweme.setFieldQuietly(douyin.aweme.ipAttribution, region)
            YLog.info("$TAG: publish region city=$cityCode, ipAttribution '$current' -> '$region'")
        }.onFailure { throwable ->
            YLog.error("$TAG: failed to apply publish region", throwable)
        }
    }
}
