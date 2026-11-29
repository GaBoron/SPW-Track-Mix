package dev.gaboron.spwtrackmix;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import static dev.gaboron.spwtrackmix.OperationProgress.Unit.AUDIO_SECONDS;
import static dev.gaboron.spwtrackmix.OperationProgress.Unit.BYTES;
import static dev.gaboron.spwtrackmix.OperationProgress.Unit.FILES;

final class PythonEngine {
    private static final String VERSION = "0.48.0";
    private static final Pattern PIP_PROGRESS = Pattern.compile("Progress (\\d+) of (\\d+)");
    private static final List<String> MODEL_FILES = List.of("BS-Rofo-SW-Fixed.ckpt", "BS-Rofo-SW-Fixed.yaml",
            "BS-Rofo-SW-Fixed.ckpt.part", "BS-Rofo-SW-Fixed.yaml.part");
    private final Path root;
    private final Path models;
    private final Path runtime;
    private final Path python;

    PythonEngine(Path root) {
        this.root = root;
        models = root.resolve("models");
        runtime = root.resolve("engine");
        python = runtime.resolve("python/Scripts/python.exe");
    }

    boolean hasModel() {
        try {
            return Files.size(models.resolve("BS-Rofo-SW-Fixed.ckpt")) == 699_412_152
                    && Files.size(models.resolve("BS-Rofo-SW-Fixed.yaml")) == 4613;
        } catch (IOException error) {
            return false;
        }
    }

    long modelBytes() {
        long bytes = 0;
        for (String name : MODEL_FILES) {
            try {
                var file = Files.readAttributes(models.resolve(name), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (file.isRegularFile()) bytes += file.size();
            } catch (IOException missing) {
                // The checkpoint and partial files may be absent.
            }
        }
        return bytes;
    }

    void prepareModel(Task task) throws IOException, InterruptedException {
        task.stage("connect");
        Path script = workerScript();
        run(task, List.of("py", "-3.13", "-u", script.toString(), "--models", models.toString()));
    }

    void removeModel(Task task) throws IOException {
        task.stage("recycle");
        var files = MODEL_FILES.stream().map(models::resolve)
                .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).toList();
        task.measure("recycle", FILES, 0, files.size());
        for (int i = 0; i < files.size(); i++) {
            task.check();
            WindowsRecycle.recycle(files.get(i));
            task.measure("recycle", FILES, i + 1, files.size());
        }
    }

    void separate(Task task, Path input, Path output, int rate, TrackMixOptions options, boolean quick)
            throws IOException, InterruptedException {
        Path script = workerScript();
        ensureRuntime(task);
        var command = new ArrayList<>(List.of(python.toString(), "-u", script.toString(), "--models",
                models.toString(), "--input", input.toString(), "--output", output.toString(),
                "--rate", Integer.toString(rate)));
        if (options.cpu()) {
            command.add("--cpu");
        }
        if (options.fp16()) {
            command.add("--fp16");
        }
        if (quick) {
            command.add("--quick");
        } else if (options.quality()) {
            command.add("--quality");
        }
        run(task, command);
    }

    private Path workerScript() throws IOException {
        Files.createDirectories(runtime);
        Path script = runtime.resolve("separate.py");
        try (var resource = PythonEngine.class.getResourceAsStream("/trackmix/separate.py")) {
            if (resource == null) {
                throw new IOException("插件包缺少分离脚本");
            }
            Files.copy(resource, script, StandardCopyOption.REPLACE_EXISTING);
        }
        return script;
    }

    private void ensureRuntime(Task task) throws IOException, InterruptedException {
        task.stage("runtime");
        if (!Files.isRegularFile(python)) {
            run(task, List.of("py", "-3.13", "-m", "venv", runtime.resolve("python").toString()));
        }
        try {
            run(task, List.of(python.toString(), "-c",
                    "from importlib.metadata import version; assert version('audio-separator') == '" + VERSION
                            + "'; import torch; assert torch.__version__.split('+')[0] == '2.10.0'; import onnxruntime; import audioread"));
            return;
        } catch (WorkerFailure missing) {
            task.check();
        }

        if (hasNvidia(task)) {
            try {
                installTorch(task, "cu128");
            } catch (WorkerFailure cudaUnavailable) {
                task.check();
                installTorch(task, "cpu");
            }
        } else {
            installTorch(task, "cpu");
        }
        install(task, List.of(
                "audio-separator[cpu]==" + VERSION, "torch==2.10.0", "torchvision==0.25.0", "audioread==3.0.1"));
    }

    private boolean hasNvidia(Task task) throws InterruptedException {
        try {
            run(task, List.of("nvidia-smi", "--query-gpu=name", "--format=csv,noheader"));
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private void installTorch(Task task, String build) throws IOException, InterruptedException {
        install(task, List.of(
                "--index-url", "https://download.pytorch.org/whl/" + build, "torch==2.10.0+" + build, "torchvision==0.25.0+" + build));
    }

    private void install(Task task, List<String> packages) throws IOException, InterruptedException {
        task.stage("runtime");
        var command = new ArrayList<>(List.of(python.toString(), "-m", "pip", "install",
                "--disable-pip-version-check", "--progress-bar", "raw"));
        command.addAll(packages);
        try {
            run(task, command, true);
        } catch (WorkerFailure error) {
            // Older bundled pip versions can reject raw progress before starting the install.
            if (!error.getMessage().contains("--progress-bar: invalid choice: 'raw'")) throw error;
            task.check();
            command.remove("raw");
            command.remove("--progress-bar");
            run(task, command, true);
        }
    }

    private void run(Task task, List<String> command) throws IOException, InterruptedException {
        run(task, command, false);
    }

    private void run(Task task, List<String> command, boolean pip) throws IOException, InterruptedException {
        task.check();
        var builder = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true);
        builder.environment().put("PYTHONIOENCODING", "utf-8");
        builder.environment().put("PYTHONUTF8", "1");
        builder.environment().put("PYTHONDONTWRITEBYTECODE", "1");
        builder.environment().put("OMP_NUM_THREADS", "6");
        Process process;
        try {
            process = builder.start();
        } catch (IOException error) {
            if ("py".equals(command.getFirst())) {
                throw new IOException("无法启动 Python。请安装 64 位 Python 3.13 和 Py Launcher。", error);
            }
            throw error;
        }

        var recent = new ArrayDeque<String>();
        String workerError = "";
        try {
            task.bind(process);
            try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    task.check();
                    if (line.startsWith("trackmix\terror\t")) {
                        workerError = line.substring("trackmix\terror\t".length());
                    } else if (task.workerProgress(line) || (pip && pipProgress(task, line))) {
                        continue;
                    } else if (!line.isBlank()) {
                        if (recent.size() == 8) {
                            recent.removeFirst();
                        }
                        recent.addLast(line.substring(0, Math.min(500, line.length())));
                    }
                }
            }
            int exit = process.waitFor();
            task.check();
            if (exit != 0) {
                if (workerError.isBlank()) {
                    workerError = "分离进程退出 " + exit + "。";
                    if (!recent.isEmpty()) {
                        workerError += " " + recent.getLast();
                    }
                }
                throw new WorkerFailure(workerError, String.join("\n", recent));
            }
        } finally {
            task.unbind(process);
            if (process.isAlive()) {
                Task.terminate(process);
            }
        }
    }

    private static boolean pipProgress(Task task, String line) {
        String message = line.stripLeading();
        var progress = PIP_PROGRESS.matcher(message);
        if (progress.matches()) {
            double current = Double.parseDouble(progress.group(1));
            double total = Double.parseDouble(progress.group(2));
            task.measure("dependency-download", BYTES, current, total);
            return true;
        }
        if (message.startsWith("Downloading ")) {
            task.stage("dependency-download");
        } else if (message.startsWith("Installing collected packages") || message.startsWith("Collecting ")
                || message.startsWith("Building wheel")) {
            task.stage("runtime");
        }
        return false;
    }

    static class WorkerFailure extends IOException {
        WorkerFailure(String message, String diagnostics) {
            super(message, diagnostics.isEmpty() ? null : new IOException(diagnostics));
        }
    }

    static final class Task {
        private final Consumer<OperationProgress> events;
        private final LongSupplier nanoTime;
        private final OperationProgress.Meter meter = new OperationProgress.Meter();
        private volatile boolean cancelled;
        private Process running;

        Task(Consumer<OperationProgress> events) {
            this(events, System::nanoTime);
        }

        Task(Consumer<OperationProgress> events, LongSupplier nanoTime) {
            this.events = events;
            this.nanoTime = nanoTime;
        }

        void stage(String state) {
            if (!cancelled) {
                events.accept(meter.start(state, nanoTime.getAsLong()));
            }
        }

        void measure(String state, OperationProgress.Unit unit, double completed, double total) {
            measure(state, unit, completed, total, completed);
        }

        void measure(String state, OperationProgress.Unit unit, double completed, double total, double work) {
            if (!cancelled) {
                events.accept(meter.measure(state, unit, completed, total, work, nanoTime.getAsLong()));
            }
        }

        boolean workerProgress(String line) {
            if (!line.startsWith("trackmix\t")) return false;
            String[] event = line.split("\t", 4);
            if (event.length == 2) {
                stage(event[1]);
            } else if (event.length == 4) {
                var unit = switch (event[1]) {
                    case "gpu32", "gpu16", "cpu" -> AUDIO_SECONDS;
                    default -> BYTES;
                };
                measure(event[1], unit, Double.parseDouble(event[2]), Double.parseDouble(event[3]));
            }
            return true;
        }

        boolean cancelled() {
            return cancelled;
        }

        void check() {
            if (cancelled || Thread.currentThread().isInterrupted()) {
                throw new CancellationException();
            }
        }

        synchronized void bind(Process child) {
            running = child;
            check();
        }

        synchronized void unbind(Process child) {
            if (running == child) {
                running = null;
            }
        }

        synchronized void cancel() {
            cancelled = true;
            if (running != null) {
                terminate(running);
            }
        }

        private static void terminate(Process process) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }
}
