package com.qm.qqzygisk.hook.app.chat

import android.content.Context
import android.text.Layout
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import com.qm.qqzygisk.hook.app.chat.PreviewDetail.GitHub.Language
import java.text.NumberFormat
import java.util.Locale

/** GitHub 仓库首页。语言统计稍后到达，只在简介下方追加，不移动标题和计数。 */
internal class GitHubRepositoryCard(
    context: Context,
    outgoing: Boolean,
    telegram: Boolean,
    meta: LinkPreviewMetadata,
    repo: PreviewDetail.GitHub,
) : PreviewLayout(context, outgoing, telegram) {

    init {
        if (telegram) inset(10, 10) else inset(13, 12)
        val logo = dp(if (telegram) 32 else 34)
        val header = row()
        header.addView(ImageView(context).apply {
            setImageDrawable(PreviewIcon.GITHUB.drawable(logo, ink))
            contentDescription = "GitHub"
        }, LayoutParams(logo, logo))
        header.addView(column().apply {
            textDirection = View.TEXT_DIRECTION_LTR
            val name = meta.title.substringAfter('/')
            // 只为显示添加换行机会，尽量在仓库名的分隔符处断行。
            val title = name.replace("-", "-\u200B").replace("_", "_\u200B")
            addView(label(title, 17f, ink, lines = 2, bold = true).apply {
                contentDescription = name
                breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
            })
            addView(label("@" + meta.title.substringBefore('/'), 12f, muted), below(1))
        }, flexible(9))
        val stats = column()
        val gold = if (outgoing) 0xffffe191.toInt() else color(0xffd29912, 0xffe3b341)
        stats.count(repo.stars, PreviewIcon.STAR, "星标", gold)
        stats.count(repo.forks, PreviewIcon.FORK, "分叉", muted)
        if (stats.childCount > 0) {
            header.addView(stats, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
        }
        addView(header)
        summary(meta, top = if (telegram) 7 else 9, tint = secondary)
        if (repo.languages.isNotEmpty()) {
            languages(repo.languages)
        } else if (!repo.language.isNullOrBlank()) {
            addView(languageLabel(repo.language, languageColor(repo.language, 0)), below(9))
        }
    }

    private fun LinearLayout.count(raw: String?, symbol: PreviewIcon, name: String, tint: Int) {
        if (raw.isNullOrBlank()) return
        val value = raw.toLongOrNull()?.let { NumberFormat.getIntegerInstance(Locale.US).format(it) } ?: raw
        addView(label(value, 12f, secondary).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            fontFeatureSettings = "tnum"
            maxWidth = dp(74)
            icon(symbol, 13, tint, 4)
            contentDescription = "$name $raw"
        }, below(if (childCount == 0) 0 else 4))
    }

    private fun languageLabel(name: String, tint: Int) = label(name, 11.5f, ink).apply {
        val dot = rounded(tint, 4).apply { setBounds(0, 0, dp(7), dp(7)) }
        setCompoundDrawablesRelative(dot, null, null, null)
        compoundDrawablePadding = dp(4)
    }

    private fun languages(languages: List<Language>) {
        val bar = row()
        val labels = languages.mapIndexed { index, language ->
            val tint = languageColor(language.name, index)
            bar.addView(View(context).apply { setBackgroundColor(tint) },
                LayoutParams(0, LayoutParams.MATCH_PARENT, language.fraction.toFloat()))
            val percent = percent(language.fraction)
            row().apply {
                contentDescription = "${language.name} $percent"
                addView(languageLabel(language.name, tint), flexible())
                addView(label(percent, 11.5f, muted).apply { setPaddingRelative(dp(3), 0, 0, 0) })
            }
        }
        addView(roundedFrame(3).apply { addView(bar) }, LayoutParams(LayoutParams.MATCH_PARENT, dp(5)).apply {
            topMargin = dp(if (telegram) 9 else 11)
        })
        labels.chunked(2).forEachIndexed { index, cells ->
            val line = row()
            line.addView(cells.first(), flexible())
            if (labels.size > 1) line.addView(cells.getOrNull(1) ?: View(context), flexible(12))
            addView(line, below(if (index == 0) 7 else 4))
        }
    }

    private fun percent(fraction: Double) = when {
        fraction == 1.0 -> "100%"
        fraction < 0.001 -> "<0.1%"
        fraction > 0.999 -> ">99.9%"
        else -> String.format(Locale.ROOT, "%.1f%%", fraction * 100)
    }

    private fun languageColor(name: String, index: Int): Int = when (name) {
        "Kotlin" -> 0xffa97bff
        "Java" -> 0xffb07219
        "JavaScript" -> 0xfff1e05a
        "TypeScript" -> if (outgoing) 0xffb4deff else 0xff3178c6
        "Vue" -> 0xff41b883
        "CSS" -> 0xff663399
        "HTML" -> 0xffe34c26
        "Python" -> if (outgoing) 0xff9cbff1 else 0xff3572a5
        "Go" -> if (outgoing) 0xff67f0ff else 0xff00add8
        "Rust" -> 0xffdea584
        "C" -> 0xff555555
        "C++" -> 0xfff34b7d
        "C#" -> 0xff178600
        "Dart" -> 0xff00b4ab
        "Shell" -> 0xff89e051
        "其他" -> 0xffa0a9b4
        else -> when (index) {
            0 -> 0xff8156c4
            1 -> 0xffe79536
            2 -> 0xff1ba889
            else -> 0xffde618d
        }
    }.toInt()
}
