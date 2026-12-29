@file:OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class)

package dev.gaboron.spwtrackmix

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Button
import com.moriafly.salt.ui.ButtonAppearance
import com.moriafly.salt.ui.ButtonIntent
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.dialog.AdaptiveDialogSize
import com.moriafly.salt.ui.dialog.BasicAdaptiveDialog
import java.io.IOException

@Composable
internal fun PresetDialog(presets: MixPresets, snapshot: TrackMixSession.Status, dismiss: () -> Unit) {
    val input = rememberTextFieldState()
    val name = input.text.toString()
    var deleting by remember(name) { mutableStateOf(false) }
    var error by remember(name) { mutableStateOf("") }
    val existing = snapshot.presets().find { it.name() == name.trim() }
    fun commit(action: () -> Unit) {
        try {
            action()
            dismiss()
        } catch (invalid: IllegalArgumentException) {
            error = invalid.message.orEmpty()
        } catch (failure: IOException) {
            error = "无法写入预设，请检查插件数据目录"
            System.getLogger("Track Mix").log(System.Logger.Level.WARNING, "Cannot write presets", failure)
        }
    }
    BasicAdaptiveDialog(dismiss, AdaptiveDialogSize.Max) {
        Column(
            Modifier.fillMaxWidth().clip(SaltTheme.shapes.large).background(SaltTheme.colors.popup)
                .heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("保存预设", style = SaltTheme.textStyles.largeTitle)
            Text("保存「${snapshot.selection().track().title()}」的六轨音量、静音和独奏状态",
                style = SaltTheme.textStyles.sub, color = SaltTheme.colors.subText)
            Text("预设名称", style = SaltTheme.textStyles.main)
            BasicTextField(input, lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier.fillMaxWidth().border(1.dp, SaltTheme.colors.subText, SaltTheme.shapes.large)
                    .padding(12.dp),
                textStyle = SaltTheme.textStyles.main.copy(color = SaltTheme.colors.text),
                cursorBrush = SolidColor(SaltTheme.colors.text),
                decorator = { field ->
                    if (name.isEmpty()) Text("例如：突出人声、去鼓练习", color = SaltTheme.colors.subText)
                    field()
                })
            if (error.isNotEmpty()) Text(error, color = SaltTheme.colors.warning)
            if (deleting) Text("删除预设「$name」？", color = SaltTheme.colors.warning)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!deleting) {
                    Button(onClick = { commit { presets.save(name, snapshot.mix()) } },
                        text = if (existing == null) "保存" else "覆盖同名预设",
                        enabled = name.isNotBlank(), size = ControlSize.Small)
                }
                if (existing != null) {
                    Button(onClick = {
                        if (deleting) commit { presets.remove(existing) } else deleting = true
                    }, text = if (deleting) "确认删除" else "删除", intent = ButtonIntent.Destructive,
                        appearance = ButtonAppearance.Subtle, size = ControlSize.Small)
                }
                Button(onClick = { if (deleting) deleting = false else dismiss() }, text = "取消",
                    appearance = ButtonAppearance.Plain, size = ControlSize.Small)
            }
            if (snapshot.presets().isNotEmpty() && !deleting) {
                Text("选择已有预设可覆盖或删除", style = SaltTheme.textStyles.sub, color = SaltTheme.colors.subText)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    snapshot.presets().forEach { item ->
                        Button(onClick = { input.setTextAndPlaceCursorAtEnd(item.name()) }, text = item.name(),
                            appearance = ButtonAppearance.Subtle, size = ControlSize.Small)
                    }
                }
            }
        }
    }
}
