package com.example.localagent

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** AIの返事の1かたまり。 */
internal sealed interface Block {
    data class Paragraph(val text: String) : Block
    data class Heading(val text: String) : Block
    data class Bullet(val mark: String, val text: String) : Block
    data class Code(val text: String) : Block
}

/** 小さいモデルがよく使うMarkdownだけを読む。書きかけの文でも崩れない。 */
internal object RichTextParser {
    private val HEADING = Regex("^#{1,6}\\s+(.*)$")
    private val BULLET = Regex("^\\s*[*\\-•・]\\s+(.*)$")
    private val NUMBERED = Regex("^\\s*(\\d{1,2})[.)]\\s+(.*)$")

    fun parse(text: String): List<Block> {
        val blocks = mutableListOf<Block>()
        val paragraph = mutableListOf<String>()
        var code: MutableList<String>? = null
        fun flush() {
            if (paragraph.isNotEmpty()) blocks += Block.Paragraph(paragraph.joinToString("\n"))
            paragraph.clear()
        }
        for (line in text.lines()) {
            val open = code
            if (line.trimStart().startsWith("```")) {
                if (open == null) {
                    flush()
                    code = mutableListOf()
                } else {
                    blocks += Block.Code(open.joinToString("\n"))
                    code = null
                }
                continue
            }
            if (open != null) {
                open += line
                continue
            }
            val heading = HEADING.find(line)
            val bullet = BULLET.find(line)
            val numbered = NUMBERED.find(line)
            when {
                line.isBlank() -> flush()
                heading != null -> {
                    flush()
                    blocks += Block.Heading(heading.groupValues[1])
                }

                bullet != null -> {
                    flush()
                    blocks += Block.Bullet("・", bullet.groupValues[1])
                }

                numbered != null -> {
                    flush()
                    blocks += Block.Bullet(numbered.groupValues[1] + ".", numbered.groupValues[2])
                }

                else -> paragraph += line
            }
        }
        flush()
        code?.let { blocks += Block.Code(it.joinToString("\n")) }
        return blocks
    }

    /** 太字と、文中のコード。閉じていない記号は消して見せる。 */
    fun inline(text: String): AnnotatedString = buildAnnotatedString {
        text.split("**").forEachIndexed { i, part ->
            val bold = i % 2 == 1
            part.split('`').forEachIndexed { j, piece ->
                withStyle(
                    SpanStyle(
                        fontWeight = if (bold) FontWeight.SemiBold else null,
                        fontFamily = if (j % 2 == 1) FontFamily.Monospace else null,
                    ),
                ) { append(piece) }
            }
        }
    }
}

@Composable
internal fun RichText(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { RichTextParser.parse(text) }
    val type = MaterialTheme.typography
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        blocks.forEach { block ->
            when (block) {
                is Block.Paragraph -> Text(RichTextParser.inline(block.text), style = type.bodyLarge)
                is Block.Heading -> Text(
                    RichTextParser.inline(block.text),
                    Modifier.padding(top = 6.dp),
                    style = type.titleMedium,
                )

                is Block.Bullet -> Row {
                    Text(
                        block.mark,
                        Modifier.widthIn(min = 22.dp),
                        style = type.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(RichTextParser.inline(block.text), Modifier.weight(1f), style = type.bodyLarge)
                }

                is Block.Code -> Text(
                    block.text,
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .horizontalScroll(rememberScrollState())
                        .padding(14.dp),
                    style = type.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    softWrap = false,
                )
            }
        }
    }
}
