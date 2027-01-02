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
 * Bind callbacks never block: cache hits are applied immediately, misses only trigger a
 * background prefetch (like the iOS DYYY tweak) and take effect on the next bind.
 *
 * Additionally, the whole preloaded feed batch is prefetched through
 * `feedResponseHandler.processAwemeList()`, so results are usually ready before the user
 * actually swipes to an overseas video.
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
        installPrefetchHook().onFailure { throwable ->
            YLog.error("$TAG: failed to install foreign region prefetch hook", throwable)
        }
    }

    /**
     * 抖音会提前加载相邻视频的数据：feed 响应里的整批 Aweme 都会经过
     * `feedResponseHandler.processAwemeList()`。在这里对整批国外视频提前发起
     * Wikidata 预取，用户滑到该视频前请求大多已完成，绑定即可命中缓存，
     * 避免滑动卡顿与首次显示原文。
     */
    private fun installPrefetchHook(): Result<YukiHookCreator.MemberHooker<*>.Handle> = runCatching {
        requireNotNull(
            douyin.feedResponseHandler.selfClass
        ) {
            "feedResponseHandler selfClass is null"
        }.resolveMethod(
            douyin.feedResponseHandler.processAwemeList()
        ).intercept {
            try {
                val awemeList = args.firstNotNullOfOrNull { it as? MutableList<*> }
                if (awemeList != null) {
                    val language = ConfigManager.feed.foreignIpAttributionLanguage.value
                    var prefetched = 0
                    for (aweme in awemeList) {
                        if (aweme == null) continue
                        val region = aweme.getFieldOrNull<String>(douyin.aweme.region)
                        val ipAttribution = aweme.getFieldOrNull<String>(douyin.aweme.ipAttribution)
                        val city = aweme.getFieldOrNull<String>(douyin.aweme.city)
                        if (IpRegionClassifier.classify(region, ipAttribution, city) != RegionKind.FOREIGN) continue
                        // prefetch 自带缓存 / in-flight / 负缓存去重
                        if (ForeignRegionResolver.cached(language, city) == null) {
                            ForeignRegionResolver.prefetch(language, city)
                            prefetched++
                        }
                    }
                    if (prefetched > 0) {
                        YLog.info("$TAG: prefetched $prefetched foreign region(s) from feed response")
                    }
                }
            } catch (t: Throwable) {
                YLog.error("$TAG: foreign region prefetch failed", t)
            }
            proceed()
        }.apply {
            onCallbackFailure { _, throwable ->
                YLog.error(
                    "$TAG: foreign region prefetch callback failed",
                    throwable
                )
            }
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

        val language = ConfigManager.feed.foreignIpAttributionLanguage.value
        // 与 iOS DYYY 一致：bind 不阻塞。缓存命中直接写回；未命中只触发后台预取，
        // 结果在下次绑定（滑回 / 重进）时生效。
        val resolved = ForeignRegionResolver.cached(language, city) ?: run {
            ForeignRegionResolver.prefetch(language, city)
            return
        }
        if (ipAttribution == resolved) return

        aweme.setField(douyin.aweme.ipAttribution, resolved)
        YLog.info("$TAG: refined foreign IP attribution: city=$city, '$ipAttribution' -> '$resolved'")
    }
}
