package com.qm.qqzygisk.hook.app.chat

import android.content.Context
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.widget.ImageView

/** 站点卡片只负责排版。点击仍由外层气泡统一打开消息中的原始链接。 */
internal class SitePreviewCard(
    context: Context,
    outgoing: Boolean,
    telegram: Boolean,
    private val data: LinkPreviewData,
    private val info: PreviewDetail.Site,
) : PreviewLayout(context, outgoing, telegram) {
    private val meta = data.metadata
    private val site = info.site
    private val accent = if (outgoing) ink else when (site) {
        PreviewSite.DOUYIN, PreviewSite.X -> ink
        PreviewSite.YOUTUBE, PreviewSite.JD -> color(0xffd51326, 0xffff8877)
        PreviewSite.NETEASE, PreviewSite.REDNOTE -> color(0xffdb1f3a, 0xffff888b)
        PreviewSite.QQ_MUSIC, PreviewSite.WECHAT -> color(0xff008458, 0xff55e4aa)
        PreviewSite.STEAM -> color(0xff1a4977, 0xff84ccff)
        PreviewSite.WEIBO, PreviewSite.TAOBAO -> color(0xffdb4214, 0xffff995a)
        PreviewSite.ZHIHU -> color(0xff1266e4, 0xff8dbfff)
    }

    init {
        when (site) {
            PreviewSite.YOUTUBE -> youtube()
            PreviewSite.DOUYIN, PreviewSite.REDNOTE -> portrait()
            PreviewSite.NETEASE, PreviewSite.QQ_MUSIC -> music()
            PreviewSite.WECHAT -> article()
            PreviewSite.STEAM -> game()
            PreviewSite.X, PreviewSite.WEIBO -> post()
            PreviewSite.ZHIHU -> question()
            PreviewSite.JD, PreviewSite.TAOBAO -> product()
        }
    }

    private fun brand(): View {
        val symbol = when (site) {
            PreviewSite.YOUTUBE -> PreviewIcon.YOUTUBE
            PreviewSite.DOUYIN -> PreviewIcon.DOUYIN
            PreviewSite.NETEASE -> PreviewIcon.NETEASE
            PreviewSite.QQ_MUSIC -> PreviewIcon.MUSIC
            PreviewSite.WECHAT -> PreviewIcon.WECHAT
            PreviewSite.STEAM -> PreviewIcon.STEAM
            PreviewSite.WEIBO -> PreviewIcon.WEIBO
            PreviewSite.ZHIHU -> PreviewIcon.ZHIHU
            PreviewSite.REDNOTE, PreviewSite.X -> {
                // 小红书的字标位于 24 × 24 图标中部，裁去上下的透明区域。
                val red = site == PreviewSite.REDNOTE
                val width = dp(if (red) 44 else 16)
                val logo = if (red) PreviewIcon.REDNOTE else PreviewIcon.X
                return ImageView(context).apply {
                    layoutParams = LayoutParams(width, dp(18))
                    scaleType = ImageView.ScaleType.CENTER
                    setImageDrawable(logo.drawable(width, accent))
                    contentDescription = site.label
                }
            }
            PreviewSite.TAOBAO -> return row().apply {
                addView(label("淘", 11f, if (outgoing) 0xff0099ff.toInt() else Color.WHITE, bold = true).apply {
                    gravity = Gravity.CENTER
                    background = rounded(accent, 4)
                }, LayoutParams(dp(16), dp(16)))
                addView(label("淘宝", 12f, accent, bold = true).apply { setPadding(dp(4), 0, 0, 0) })
            }
            PreviewSite.JD -> return label("JD  京东", 12f, accent, bold = true)
        }
        val youtube = site == PreviewSite.YOUTUBE
        return label(site.label, if (youtube) 13f else 12f, accent, bold = true).apply {
            icon(symbol, if (youtube) 18 else 16, accent, 4)
        }
    }

    private fun credit(right: String?, size: Float = 12f) = row().apply {
        addView(brand())
        right?.let { addView(label(it, size, muted).apply { gravity = Gravity.END }, flexible(6)) }
    }

    private fun byline(large: Boolean = false) = row().apply {
        val size = if (large) 26 else 19
        data.avatar?.let { addView(image(it, size), LayoutParams(dp(size), dp(size))) }
        info.author?.let {
            addView(label(it, if (large) 14f else 12f, if (large) ink else muted, bold = large),
                flexible(if (data.avatar == null) 0 else if (large) 7 else 5))
        }
    }

    private fun youtube() {
        val stats = row().apply {
            val tint = if (data.thumbnail != null) Color.WHITE else muted
            addView(label(info.stats.orEmpty(), 12f, tint).apply {
                if (info.stats != null) icon(PreviewIcon.PLAY, 14, tint, 5)
            }, flexible())
            info.duration?.let {
                addView(label(it, 12f, Color.WHITE, bold = true).apply {
                    background = rounded(0xb3000000.toInt(), 4)
                    inset(5, 1)
                })
            }
        }.takeIf { info.duration != null || info.stats != null }
        data.thumbnail?.let { addView(cover(it, stats)) }
        addView(column().apply {
            inset(13, 12)
            line(meta.title, 0, 15.5f)
            if (data.thumbnail == null && stats != null) addView(stats, below(6))
            addView(credit(info.author), below(9))
        })
    }

    private fun portrait() {
        val video = site == PreviewSite.DOUYIN
        addView(row().apply {
            inset(13, 12)
            data.thumbnail?.let { bitmap ->
                val frame = roundedFrame(6).apply {
                    addView(image(bitmap, 0))
                    info.duration?.let {
                        overlay(label(it, 12f, Color.WHITE).apply {
                            icon(PreviewIcon.PLAY, 14, Color.WHITE, 5)
                        }, portrait = true)
                    }
                }
                addView(frame, LayoutParams(dp(86), dp(132)))
            }
            addView(column().apply {
                line(meta.title, 0, 15.5f)
                if (info.author != null || data.avatar != null) addView(byline(), below(8))
                info.stats?.let {
                    addView(label(it, 12f, muted).apply {
                        icon(if (video) PreviewIcon.HEART else PreviewIcon.BOOKMARK_STAR, 14, muted, 4)
                    }, below(7))
                }
                if (data.thumbnail != null) addView(View(context), LayoutParams(1, 0, 1f))
                addView(credit(null), below(9))
            }, flexible(if (data.thumbnail != null) 12 else 0).apply {
                if (data.thumbnail != null) height = LayoutParams.MATCH_PARENT
            })
        })
    }

    private fun music() {
        inset(13, 12)
        addView(row().apply {
            data.thumbnail?.let { addView(image(it, 6), LayoutParams(dp(67), dp(67))) }
            addView(column().apply {
                line(meta.title, 0, 16f)
                info.author?.let { addView(label(it, 13f, secondary), below(3)) }
                addView(credit(null), below(5))
            }, flexible(if (data.thumbnail != null) 11 else 0))
            addView(ImageView(context).apply {
                background = rounded(Color.TRANSPARENT, 16).apply { setStroke(dp(1), accent) }
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(PreviewIcon.PLAY.drawable(dp(15), accent))
                setPadding(dp(9), dp(8), dp(7), dp(8))
                contentDescription = "在${site.label}打开"
            }, square(31))
        })
    }

    private fun article() {
        inset(13, 13)
        addView(credit(info.author))
        addView(row().apply {
            addView(label(meta.title, 15.5f, ink, 3, bold = true), flexible())
            data.thumbnail?.let { addView(image(it, 5), square(60)) }
        }, below(8))
        summary(meta, 9)
    }

    private fun price(value: String, size: Float, tint: Int) = label(value, size, tint, bold = true).apply {
        val unit = value.indexOfFirst { it.isDigit() || it == '?' || it == '？' }
        if (unit > 0) text = SpannableString(value).apply {
            setSpan(RelativeSizeSpan(13f / size), 0, unit, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun game() {
        data.thumbnail?.let { addView(cover(it, ratioWidth = 460, ratioHeight = 215)) }
        addView(column().apply {
            inset(13, 12)
            addView(row().apply {
                addView(label(meta.title, 17f, ink, 2, bold = true).apply {
                    minHeight = dp(23)
                    gravity = Gravity.CENTER_VERTICAL
                }, flexible())
                info.discount?.let {
                    addView(label(it, 12f, if (outgoing) ink else color(0xff1e702e, 0xff9cebab), bold = true).apply {
                        background = rounded(if (outgoing) 0x33ffffff else color(0xffdfefdf, 0xff335044), 4)
                        inset(5, 1)
                        minHeight = dp(20)
                        gravity = Gravity.CENTER
                    }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(5) })
                }
                info.price?.let {
                    addView(price(it, 16f, ink).apply { maxWidth = dp(96) },
                        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(7) })
                }
            })
            val subtitle = listOfNotNull(info.author, info.kind).joinToString(" · ")
            if (subtitle.isNotBlank()) addView(label(subtitle, 13f, secondary).apply {
                minHeight = dp(20)
                gravity = Gravity.CENTER_VERTICAL
            }, below(4))
            addView(credit(info.stats), below(9))
        })
    }

    private fun post() {
        inset(13, 12)
        addView(row().apply {
            addView(byline(large = true), flexible())
            addView(brand())
        })
        addView(label(meta.description.ifBlank { meta.title }, 14f, ink, 4).apply {
            minHeight = dp(21)
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(dp(1).toFloat(), 1f)
        }, below(9))
        val photos = listOfNotNull(data.thumbnail) + data.gallery
        if (photos.isEmpty()) return
        val strip = row().apply {
            photos.forEachIndexed { i, bitmap ->
                addView(image(bitmap, 0), flexible(if (i == 0) 0 else 3).apply {
                    height = dp(if (photos.size == 1) 122 else 85)
                })
            }
        }
        addView(roundedFrame(6).apply { addView(strip) }, below(11))
    }

    private fun question() {
        inset(13, 12)
        addView(credit(info.kind))
        line(meta.title, 8, 16f)
        summary(meta, 6, lines = 3, tint = secondary)
        if (info.author == null && data.avatar == null && info.stats == null) return
        addView(row().apply {
            addView(byline(), flexible())
            info.stats?.let { addView(label(it, 12f, muted)) }
        }, below(9))
    }

    private fun product() {
        inset(13, 12)
        addView(row().apply {
            data.thumbnail?.let {
                addView(image(it, 6).apply {
                    setBackgroundColor(Color.WHITE)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LayoutParams(dp(88), dp(88)))
            }
            addView(column().apply {
                line(meta.title, 0, 14.5f)
                info.price?.let {
                    addView(price(it, 18f, if (outgoing) ink else color(0xffdc4214, 0xffff9e78)), below(4))
                }
                addView(credit(info.author, 11f), below(4))
            }, flexible(if (data.thumbnail == null) 0 else 11))
        })
    }
}
