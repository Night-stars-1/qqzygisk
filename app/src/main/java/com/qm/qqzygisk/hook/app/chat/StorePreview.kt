package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.util.Locale

/** 只读取当前商品的公开信息，保留价格中的问号，跳过推荐商品和组合包。 */
internal object StorePreview {
    private val amount = Regex("""[\d?？]{1,10}(?:\.[\d?？]{1,2})?""")
    private val suffix = Regex("""(?:【图片 价格 品牌 评论】)?[-_－]\s*(?:淘宝网?|天猫(?:tmall\.com)?|京东)$""")

    fun parse(site: PreviewSite, url: HttpUrl, page: PreviewPage, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val doc = page.doc
        if (site == PreviewSite.STEAM) {
            if (url.pathSegments.firstOrNull() != "app" || url.pathSegments.getOrNull(1)?.toLongOrNull() == null) return base
            return steam(page, base)
        }

        val jd = site == PreviewSite.JD
        val product = page.schema?.takeIf { it.optString("@type").substringAfterLast('/') == "Product" }
        val info = if (jd) jdInfo(doc) else null
        val heading = doc.selectFirst(if (jd) "#itemName, .sku-name" else "#J_Title h3, .tb-main-title")
        val name = info?.optJSONObject("product")?.field("skuName") ?: product?.field("name")
            ?: heading?.text()?.takeIf(String::isNotBlank)
        val itemLink = if (jd) {
            url.host == "item.jd.com" || url.host == "item.m.jd.com"
        } else {
            url.queryParameter("id")?.toLongOrNull() != null || url.encodedPath.startsWith("/item/")
        }
        if (name == null && (!itemLink || base.imageUrl == null || base.title == url.host)) return base

        val offer = product?.optJSONObject("offers")
        val seller = info?.optJSONObject("stock")?.optJSONObject("D")?.field("shopName")
            ?: offer?.optJSONObject("seller")?.field("name")
            ?: doc.selectFirst(if (jd) ".name .J-hove-wrap a, .shop-name" else ".tb-shop-name a, .shopLink")
                ?.text()?.takeIf(String::isNotBlank)
        val price = info?.optJSONObject("priceFloor")?.field("price")
            ?: offer?.field("price") ?: page.meta("product:price:amount", "og:price:amount", "price")
        val currency = offer?.field("priceCurrency")
            ?: page.meta("product:price:currency", "og:price:currency", "priceCurrency") ?: "CNY"
        val photo = doc.selectFirst(if (jd) "#firstImg, #spec-img" else "#J_ImgBooth, #J_ImgBoothMain")
        val image = page.image(photo?.attr("src")) ?: base.imageUrl
            ?: page.image(product?.optJSONArray("image")?.opt(0) as? String ?: product?.opt("image") as? String)
        return base.copy(
            title = name ?: base.title.replace(suffix, "").trim(),
            imageUrl = image,
            detail = PreviewDetail.Site(site, author = seller?.take(64), price = money(price, currency)),
        )
    }

    private fun steam(page: PreviewPage, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val doc = page.doc
        val title = doc.selectFirst("#appHubAppName")?.text()?.takeIf(String::isNotBlank) ?: return base
        val genre = doc.selectFirst("#genresAndManufacturer a[href*='/genre/']")?.text()?.take(32)
        val single = doc.selectFirst(".game_area_details_specs_ctn .label")?.text() == "单人"
        val price = page.meta("price")?.takeIf(amount::matches)
        val currency = page.meta("priceCurrency")
        val numericPrice = price?.toBigDecimalOrNull()
        val free = numericPrice?.signum() == 0 && doc.selectFirst("#freeGameBtn") != null
        // Steam 的购买区可能列出多个版本。首个版本与页面标价一致时才附带折扣。
        val sale = doc.selectFirst("#game_area_purchase .game_area_purchase_game")
            ?.selectFirst(".game_purchase_discount[data-price-final]")
        val cents = numericPrice?.movePointRight(2)?.toLong()
        val discount = if (cents != null && sale != null && sale.attr("data-price-final").toLongOrNull() == cents) {
            sale.attr("data-discount").toIntOrNull()?.takeIf { it in 1..100 }
        } else null
        return base.copy(
            title = title,
            imageUrl = page.image(doc.selectFirst(".game_header_image_full")?.attr("src")) ?: base.imageUrl,
            detail = PreviewDetail.Site(
                site = PreviewSite.STEAM,
                author = doc.selectFirst("#developers_list a")?.text()?.take(64),
                kind = if (single && genre != null) "单人$genre" else genre,
                stats = doc.selectFirst("#userReviews [itemprop=aggregateRating] .game_review_summary")?.text()?.take(40),
                price = if (free) "免费" else money(price, currency),
                discount = discount?.let { "−$it%" },
            ),
        )
    }

    private fun jdInfo(doc: Document): JSONObject? {
        val marker = "window._itemInfo = ("
        val data = doc.select("script:not([src])").asSequence().map { it.data() }
            .firstOrNull { marker in it }?.substringAfter(marker)?.substringBefore("});", "") ?: return null
        // 京东移动页对象的最后一项可能带尾逗号。
        return runCatching { JSONObject(data.trimEnd().removeSuffix(",") + "}") }.getOrNull()
    }

    private fun money(raw: String?, currency: String?): String? {
        if (raw == null || !amount.matches(raw)) return null
        val unit = when (currency) {
            "CNY" -> "¥"
            "HKD" -> "HK$"
            "USD" -> "$"
            else -> currency?.takeIf { it.length == 3 && it.all { c -> c in 'A'..'Z' } }?.plus(" ")
        }
        if ('?' in raw || '？' in raw) return unit.orEmpty() + raw
        if (unit == null) return null
        val value = raw.toBigDecimalOrNull()?.takeIf { it.signum() > 0 } ?: return null
        return unit + String.format(Locale.US, if (value.scale() == 0) "%,.0f" else "%,.2f", value)
    }
}
