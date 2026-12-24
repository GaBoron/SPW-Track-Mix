@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package dev.gaboron.spwtrackmix

import com.xuncorp.spw.workshop.api.WorkshopApi
import java.awt.EventQueue
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

internal class MixExportActions(private val session: TrackMixSession) : AutoCloseable {
    private val picking = AtomicBoolean()
    @Volatile private var closed = false

    fun chooseAndExport() = chooseAndExport(null)

    fun chooseAndExport(expected: TrackMixSession.Track?) {
        if (closed || !picking.compareAndSet(false, true)) return
        val request = session.prepareExport(expected)
        if (request == null) {
            picking.set(false)
            toast("请先完成当前歌曲分离后再导出", WorkshopApi.Ui.ToastType.Warning)
            return
        }
        EventQueue.invokeLater {
            if (closed) {
                picking.set(false)
                return@invokeLater
            }
            val owner = try {
                activeWindowHandle()
            } catch (failure: RuntimeException) {
                picking.set(false)
                reportPickerFailure(failure)
                return@invokeLater
            }
            Thread.ofPlatform().daemon().name("Track Mix FLAC export picker").start {
                try {
                    val target = WindowsSaveFilePicker.saveFlac(owner, request.defaultDirectory(), request.defaultFileName())
                        ?: return@start
                    export(request, target)
                } catch (failure: Throwable) {
                    reportPickerFailure(failure)
                } finally {
                    picking.set(false)
                }
            }
        }
    }

    private fun reportPickerFailure(failure: Throwable) {
        System.getLogger(javaClass.name).log(System.Logger.Level.WARNING, "Could not open FLAC save dialog", failure)
        toast("无法打开 Windows 保存对话框", WorkshopApi.Ui.ToastType.Error)
    }

    private fun export(request: TrackMixSession.ExportRequest, target: Path) {
        if (closed) return
        val accepted = session.exportMix(request, target) { result ->
            toast(result.message(), if (result.success()) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Warning)
        }
        if (!accepted) {
            toast("当前无法加入导出任务", WorkshopApi.Ui.ToastType.Warning)
        }
    }

    private fun toast(message: String, type: WorkshopApi.Ui.ToastType) {
        EventQueue.invokeLater {
            if (!closed) WorkshopApi.ui.toast(message, type)
        }
    }

    override fun close() {
        closed = true
    }
}
