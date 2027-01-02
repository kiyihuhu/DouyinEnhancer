package io.github.twyora.douyinenhancer.utils

enum class RegionKind {
    CN,
    FOREIGN,
    UNKNOWN
}

/**
 * Classifies a feed item as domestic (CN), overseas (FOREIGN) or unknown based on the
 * plaintext fields of `Aweme`:
 * - `region`: ISO country code ("CN" / "US" / "DE" / may be empty)
 * - `ipAttribution`: Chinese province name or country name ("四川" / "美国" / "日本" / "null")
 * - `city`: domestic 6-digit GB division code or a GeoNames id for overseas items
 */
object IpRegionClassifier {
    private val CN_PROVINCES = listOf(
        "北京", "天津", "上海", "重庆", "河北", "山西", "辽宁", "吉林", "黑龙江", "江苏", "浙江",
        "安徽", "福建", "江西", "山东", "河南", "湖北", "湖南", "广东", "海南", "四川", "贵州",
        "云南", "陕西", "甘肃", "青海", "台湾", "内蒙古", "广西", "西藏", "宁夏", "新疆", "香港", "澳门"
    )

    fun classify(region: String?, ipAttribution: String?, city: String?): RegionKind {
        val c = city.orEmpty()

        // 港澳台：city 为 71/81/82 开头，或 ipAttribution 带“中国/台湾/香港/澳门”
        // → 归为国内（不走国外 GeoNames 查询；国内逻辑查不到时会保持原文）
        if (c.startsWith("71") || c.startsWith("81") || c.startsWith("82")) return RegionKind.CN
        if (!ipAttribution.isNullOrEmpty() && (
                ipAttribution.contains("中国") || ipAttribution.contains("台湾") ||
                    ipAttribution.contains("香港") || ipAttribution.contains("澳门")
                )
        ) {
            return RegionKind.CN
        }

        // 1) region 为有效值（非空且非 "null"）：CN → 国内，其它 → 国外
        val r = region?.takeUnless { it.isBlank() || it == "null" }
        if (r != null) {
            return if (r.equals("CN", ignoreCase = true)) RegionKind.CN else RegionKind.FOREIGN
        }

        // 2) region 为空或无效值（""、"null"、缺字段等）→ 回退看 ipAttribution
        val i = ipAttribution?.takeUnless { it.isBlank() || it == "null" }
        if (i != null) {
            return if (CN_PROVINCES.any { i.contains(it) }) RegionKind.CN else RegionKind.FOREIGN
        }

        // 3) region 和 ipAttribution 都不可用 → 用 city 能否命中本地国内区划表兜底；
        //    命中 → 国内；否则 → 未知（不做任何改写）
        val resolved = if (c.isEmpty()) {
            null
        } else {
            runCatching { RegionResolver.default.resolve(c) }.getOrNull()
        }
        return if (resolved != null) RegionKind.CN else RegionKind.UNKNOWN
    }
}
