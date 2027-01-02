package io.github.twyora.douyinenhancer.hook.feed

import com.highcapable.yukihookapi.extension.kavaref.intercept
import com.highcapable.yukihookapi.hook.core.YukiHookCreator
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.hook.DouyinBaseHooker
import io.github.twyora.douyinenhancer.hook.HookOnMainProcess
import io.github.twyora.douyinenhancer.utils.ForeignRegionResolver
import io.github.twyora.douyinenhancer.utils.IpRegionClassifier
import io.github.twyora.douyinenhancer.utils.Reflect.getFieldOrNull
import io.github.twyora.douyinenhancer.utils.Reflect.invokeMethod
import io.github.twyora.douyinenhancer.utils.Reflect.resolveMethod
import io.github.twyora.douyinenhancer.utils.Reflect.setField
import io.github.twyora.douyinenhancer.utils.RegionKind

/**
 * Refines the IP attribution of overseas videos. For overseas items `Aweme.city` holds a
 * GeoNames id, which is resolved through Wikidata (P1566) into a place string such as
 * "美国-加利福尼亚州-克恩县" and written back to `Aweme.ipAttribution`.
 *
 * Requires both `refineIpAttribution` (parent switch) and `refineForeignIpAttribution`.
 */
@HookOnMainProcess
object FeedRefineForeignIpAttributionHooker : DouyinBaseHooker() {
    private val TAG = this::class.simpleName

    override fun onHook() {
        if (!ConfigManager.feed.refineIpAttribution.value) {
            YLog.info("$TAG: refine IP attribution is disabled, skipping foreign hook")
            return
        }
        if (!ConfigManager.feed.refineForeignIpAttribution.value) {
            YLog.info("$TAG: refine foreign IP attribution is disabled, skipping hook")
            return
        }

        installRefineForeignIpAttributionHook().onFailure { throwable ->
            YLog.error("$TAG: failed to install foreign IP attribution hook", throwable)
        }
    }

    private fun installRefineForeignIpAttributionHook(): Result<YukiHookCreator.MemberHooker<*>.Handle> = runCatching {
        requireNotNull(
            douyin.feedBellowDescTimePresenter.selfClass
        ) {
            "selfClass is null"
        }.resolveMethod(
            douyin.feedBellowDescTimePresenter.onBindSafe()
        ).intercept {
            try {
                val videoItemParams = args.firstOrNull {
                    douyin.videoItemParams.selfClass?.isInstance(it) == true
                }
                if (videoItemParams != null) {
                    val aweme = videoItemParams.invokeMethod(
                        douyin.videoItemParams.getAweme()
                    )
                    if (aweme != null) {
                        applyForeignRegion(aweme)
                    }
                }
            } catch (t: Throwable) {
                YLog.error("$TAG: failed to refine foreign IP attribution", t)
            }
            proceed()
        }.apply {
            onCallbackFailure { _, throwable ->
                YLog.error(
                    "$TAG: failed to refine foreign IP attribution",
                    throwable
                )
            }
        }
    }

    private fun applyForeignRegion(aweme: Any) {
        val region = aweme.getFieldOrNull<String>(douyin.aweme.region)
        val ipAttribution = aweme.getFieldOrNull<String>(douyin.aweme.ipAttribution)
        val city = aweme.getFieldOrNull<String>(douyin.aweme.city)
        if (IpRegionClassifier.classify(region, ipAttribution, city) != RegionKind.FOREIGN) return

        val resolved = ForeignRegionResolver.resolve(
            city,
            ConfigManager.feed.foreignIpAttributionLanguage.value
        ) ?: return
        if (ipAttribution == resolved) return

        aweme.setField(douyin.aweme.ipAttribution, resolved)
        YLog.info("$TAG: refined foreign IP attribution: city=$city, '$ipAttribution' -> '$resolved'")
    }
}
