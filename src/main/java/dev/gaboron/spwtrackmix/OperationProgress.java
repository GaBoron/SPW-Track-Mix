package dev.gaboron.spwtrackmix;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** A snapshot of the current phase, with speed measured over recent work. */
record OperationProgress(String stage, double fraction, Unit unit, double rate, long startedAt,
                         long sampledAt, long sampleDuration) {
    enum Unit { BYTES, AUDIO_SECONDS, FILES }

    record View(String stage, double fraction, boolean determinate, String label) {}

    View view(long now) {
        String action = switch (stage) {
            case "" -> "准备开始";
            case "runtime" -> "准备本地推理环境";
            case "dependency-download" -> "下载推理依赖";
            case "connect" -> "连接模型下载源";
            case "download" -> "下载模型";
            case "download-config" -> "下载模型配置";
            case "verify" -> "校验模型";
            case "verify-config" -> "校验模型配置";
            case "load" -> "载入模型";
            case "decode-prepare", "decode" -> "解码原曲";
            case "prepare-input" -> "读取解码音频";
            case "resample" -> "调整音频采样率";
            case "gpu32" -> "CUDA FP32 分离";
            case "gpu16" -> "CUDA FP16 分离";
            case "cpu" -> "CPU 分离";
            case "fallback" -> "切换推理设备或精度";
            case "finish" -> "整理分离结果";
            case "write-pcm" -> "写入分离音轨";
            case "analyze" -> "分析音轨响度";
            case "encode-prepare", "encode" -> "编码 JEMA";
            case "cache", "flush" -> "保存音轨缓存";
            case "export-flac" -> "导出 FLAC";
            case "cache-directory" -> "迁移音轨缓存";
            case "recycle" -> "移入回收站";
            default -> "正在处理";
        };
        boolean determinate = fraction >= 0;
        if (determinate) {
            int percent = fraction == 1 ? 100 : Math.min(99, (int) Math.nextUp(fraction * 100));
            action += " " + percent + "%";
        }
        if (rate > 0 && now - sampledAt <= Math.max(TimeUnit.SECONDS.toNanos(4), 2 * sampleDuration)) {
            action += " · " + speed();
        } else if (!determinate || now - startedAt >= TimeUnit.SECONDS.toNanos(1)) {
            long seconds = TimeUnit.NANOSECONDS.toSeconds(Math.max(0, now - startedAt));
            action += seconds < 60 ? " · 已用 " + seconds + " 秒"
                    : String.format(Locale.ROOT, " · 已用 %d:%02d", seconds / 60, seconds % 60);
        }
        return new View(stage, Math.max(0, fraction), determinate, action);
    }

    private String speed() {
        return switch (unit) {
            case AUDIO_SECONDS -> String.format(Locale.ROOT, "%.2f× 实时", rate);
            case FILES -> String.format(Locale.ROOT, "%.1f 个/秒", rate);
            case BYTES -> {
                if (rate >= 1024 * 1024) yield String.format(Locale.ROOT, "%.1f MiB/s", rate / (1024 * 1024));
                if (rate >= 1024) yield String.format(Locale.ROOT, "%.1f KiB/s", rate / 1024);
                yield String.format(Locale.ROOT, "%.0f B/s", rate);
            }
        };
    }

    static final class Meter {
        private OperationProgress progress;
        private double total;
        private double sampledWork;

        OperationProgress start(String stage, long now) {
            return progress = new OperationProgress(stage, -1, null, 0, now, now, 0);
        }

        OperationProgress measure(String stage, Unit unit, double completed, double total, double work, long now) {
            double fraction = total > 0 ? Math.clamp(completed / total, 0, 1) : -1;
            if (progress == null || !stage.equals(progress.stage) || unit != progress.unit
                    || this.total != total || fraction < progress.fraction || work < sampledWork) {
                this.total = total;
                sampledWork = work;
                return progress = new OperationProgress(stage, fraction, unit, 0, now, now, 0);
            }
            long duration = now - progress.sampledAt;
            double rate = progress.rate;
            long sampledAt = progress.sampledAt;
            long sampleDuration = progress.sampleDuration;
            if (duration >= TimeUnit.MILLISECONDS.toNanos(400)
                    || (fraction == 1 && progress.fraction < 1 && duration > 0)) {
                rate = (work - sampledWork) * TimeUnit.SECONDS.toNanos(1) / duration;
                sampledWork = work;
                sampledAt = now;
                sampleDuration = duration;
            }
            return progress = new OperationProgress(stage, fraction, unit, rate, progress.startedAt, sampledAt, sampleDuration);
        }
    }
}
