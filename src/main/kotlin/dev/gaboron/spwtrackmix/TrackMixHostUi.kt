@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package dev.gaboron.spwtrackmix

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupMenuScope
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.classfile.ClassFile
import java.lang.classfile.Opcode
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.invoke.MethodType
import java.lang.reflect.Method

/** Exact UI bindings for the same Steam host build as the PCM hook. */
internal class TrackMixHostUi(private val session: TrackMixSession) : AutoCloseable {
    val cacheDirectories = CacheDirectoryActions(session)
    val exportActions = MixExportActions(session)
    private val loader = WorkshopApi::class.java.classLoader
    private val handles = ArrayList<HookHandle>(2)
    val navigation = resolve(loader, "com.xuncorp.voxzen.ui.navigation.AppNavigationKt", "AppNavigation",
        "(Landroidx/compose/runtime/Composer;I)V")
    val navigationCaller = resolveNavigationCaller(navigation)
    private val menuBuilder = resolveMenuBuilder(loader)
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

private fun resolveNavigationCaller(navigation: Method): Class<*> {
    val loader = navigation.declaringClass.classLoader
    val owner = navigation.declaringClass.name.replace('.', '/')
    val descriptor = MethodType.methodType(navigation.returnType, navigation.parameterTypes).toMethodDescriptorString()
    val classFile = ClassFile.of()
    // Steam 1.20.0 uses different callers for AppNavigation on its public and earlier alpha builds.
    val matches = listOf("androidx.compose.ui.\u01bc", "androidx.compose.ui.\u1001").flatMap { caller ->
        val resource = caller.replace('.', '/') + ".class"
        val model = loader.getResourceAsStream(resource)?.use { classFile.parse(it.readAllBytes()) }
            ?: return@flatMap emptyList()
        model.methods()
            .flatMap { it.code().orElse(null)?.elementList().orEmpty() }
            .filterIsInstance<InvokeInstruction>()
            .filter {
                it.opcode() == Opcode.INVOKESTATIC && it.owner().asInternalName() == owner &&
                    it.name().equalsString(navigation.name) && it.type().equalsString(descriptor)
            }
            .map { caller }
    }
    check(matches.size == 1) { "无法唯一定位 SPW 播放导航调用（找到 ${matches.size} 处）" }
    return Class.forName(matches.single(), false, loader)
}

private fun resolveMenuBuilder(loader: ClassLoader): Method {
    val descriptor = "(Lcom/xuncorp/voxzen/data/entity/Track;Lcom/xuncorp/pisces/PiscesMediaItem;" +
        "Lcom/xuncorp/voxzen/ui/navigation/Navigator;Ljava/awt/datatransfer/Clipboard;" +
        "Lcom/xuncorp/voxzen/service/PlaybackLyricsContent;Ljava/lang/String;" +
        "Landroidx/compose/runtime/State;Lcom/moriafly/salt/ui/popup/PopupMenuScope;)Lkotlin/Unit;"
    // Steam 1.20.0 builds use different obfuscated class names for the same playback menu.
    try {
        return resolve(loader, "androidx.compose.ui.\u0f4d", "\u037f", descriptor)
    } catch (_: ReflectiveOperationException) {
        return resolve(loader, "androidx.compose.ui.\u0a87", "\u037f", descriptor)
    }
}

private fun resolve(loader: ClassLoader, owner: String, name: String, descriptor: String): Method {
    val type = MethodType.fromMethodDescriptorString(descriptor, loader)
    return Class.forName(owner, false, loader).getDeclaredMethod(name, *type.parameterArray()).also {
        check(it.returnType == type.returnType() && it.trySetAccessible()) { "SPW 界面接口签名已改变" }
    }
}
