@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package dev.gaboron.spwtrackmix

import dev.gaboron.spwtrackmix.spwhooks.SpwHooks
import dev.gaboron.spwtrackmix.spwhooks.DesktopHooks
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupMenuScope
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam

/** Exact UI bindings for the same Steam host build as the PCM hook. */
internal class TrackMixHostUi(private val session: TrackMixSession) : AutoCloseable {
    val cacheDirectories = CacheDirectoryActions(session)
    val exportActions = MixExportActions(session)
    private val loader = WorkshopApi::class.java.classLoader
    private val handles = ArrayList<HookHandle>(2)
    private val hooks = SpwHooks(loader)
    private val site = hooks.resolve(DesktopHooks.NAVIGATION)
    val navigation = site.target()
    val navigationCaller = site.caller()
    private val menuBuilder = hooks.resolve(DesktopHooks.PLAYER_MENU)
    private var visible by mutableStateOf(false)
    @Volatile private var closed = false

    fun install() {
        try {
            val registry = WorkshopApi.hookRegistrar
            handles += registry.afterComposable(
                navigation.declaringClass.name, navigation.name,
                navigationCaller.name, parameterTypes = emptyList()
            ) {
                if (visible && !closed) {
                    TrackMixerDialog(session, cacheDirectories, exportActions) { visible = false }
                }
            }
            handles += installNativeMenu()
        } catch (failure: Throwable) {
            runCatching(::close).onFailure(failure::addSuppressed)
            throw failure
        }
    }

    // Select the entry when the menu is built so rebuild toggles never retransform live host code.
    @OptIn(UnstableSaltUiApi::class)
    private fun installNativeMenu(): HookHandle =
        WorkshopApi.hookRegistrar.hookMethod(menuBuilder.declaringClass.name, menuBuilder.name,
            menuBuilder.parameterTypes.map { it.name }, object : MethodHook() {
                override fun after(call: MethodHookParam) {
                    if (closed || call.throwable != null || call.isOriginalSkipped || TrackMixLink.amllRebuildsPlayer()) return
                    val scope = call.args.last() as? PopupMenuScope ?: return
                    scope.item(text = { Text("六轨混音") }, onClick = ::open)
                }
            })

    fun open() {
        if (!closed) visible = true
    }

    @Synchronized
    override fun close() {
        closed = true
        visible = false
        exportActions.close()
        cacheDirectories.close()
        var failure: Throwable? = null
        handles.asReversed().forEach { handle ->
            runCatching { handle.close() }.onFailure {
                val first = failure
                if (first == null) failure = it else first.addSuppressed(it)
            }
        }
        handles.clear()
        failure?.let { throw it }
    }
}
