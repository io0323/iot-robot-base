package com.io.iot.robot.base.presentation.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.io.iot.robot.base.presentation.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToLong

/** 数字の欄。打っている間は人の書いた文字を残し、離れたら実際の値に戻す。 */
@Composable
internal fun NumberField(
    label: String,
    value: Double,
    step: Double,
    /** 変わったら、打ちかけの文字を捨てる。 */
    revision: Int,
    isError: Boolean = false,
    signed: Boolean = false,
    whole: Boolean = false,
    onChange: (value: Double, typed: Boolean) -> Unit,
) {
    var typed by remember(revision) { mutableStateOf<String?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        NumberInput(
            label = label,
            text = typed ?: decimal(value),
            isError = isError,
            isBroken = typed?.let { parse(it, whole) == null } == true,
            signed = signed,
            onText = { text ->
                typed = text
                parse(text, whole)?.let { onChange(it, true) }
            },
            onLeave = { typed = null },
            modifier = Modifier.weight(1f),
        )

        @Composable
        fun stepButton(
            text: String,
            description: String,
            next: Double,
        ) = OutlinedButton(
            onClick = {
                typed = null
                onChange((next * 1000).roundToLong() / 1000.0, false)
            },
            modifier = Modifier.semantics { contentDescription = description },
        ) { Text(text) }
        stepButton("−", stringResource(Res.string.edit_decrease, label), value - step)
        stepButton("＋", stringResource(Res.string.edit_increase, label), value + step)
    }
}

/** 空にできる数字の欄。空なら null。 */
@Composable
internal fun OptionalNumberField(
    label: String,
    value: Double?,
    revision: Int,
    isError: Boolean,
    modifier: Modifier = Modifier,
    onChange: (Double?) -> Unit,
) {
    var typed by remember(revision) { mutableStateOf<String?>(null) }
    NumberInput(
        label = label,
        text = typed ?: value?.let(::decimal).orEmpty(),
        isError = isError,
        isBroken = typed?.let { it.isNotBlank() && parse(it) == null } == true,
        signed = true,
        onText = { text ->
            typed = text
            if (text.isBlank()) onChange(null) else parse(text)?.let(onChange)
        },
        onLeave = { typed = null },
        modifier = modifier,
    )
}

@Composable
private fun NumberInput(
    label: String,
    text: String,
    isError: Boolean,
    isBroken: Boolean,
    signed: Boolean,
    onText: (String) -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier,
) = OutlinedTextField(
    value = text,
    onValueChange = onText,
    label = { Text(label) },
    isError = isError || isBroken,
    supportingText = if (isBroken) ({ Text(stringResource(Res.string.edit_not_a_number)) }) else null,
    singleLine = true,
    // 小数用のキーボードには、負の記号がないものがある
    keyboardOptions = KeyboardOptions(keyboardType = if (signed) KeyboardType.Ascii else KeyboardType.Decimal),
    modifier = modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) onLeave() },
)

/** 日本語の入力のまま打った、全角の数字も受け取る。 */
private fun parse(
    text: String,
    whole: Boolean = false,
): Double? =
    text
        .trim()
        .map { char ->
            when (char) {
                in '０'..'９' -> '0' + (char - '０')
                '．', '。' -> '.'
                '－', '−', 'ー' -> '-'
                else -> char
            }
        }.joinToString("")
        .takeIf { (if (whole) WHOLE else NUMBER).matches(it) }
        ?.toDoubleOrNull()

/** 指数や NaN の書き方を、数として受け取らない。 */
private val NUMBER = Regex("-?[0-9]{1,6}(\\.[0-9]*)?")
private val WHOLE = Regex("[0-9]{1,6}")
