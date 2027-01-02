package dev.gaboron.spwtrackmix;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

final class PythonEngineChecks {
    public static void main(String[] args) throws Exception {
        run();
        System.out.println("PythonEngine runtime isolation and package integrity checks verified.");
    }

    static void run() throws Exception {
        environmentSanitizationCheck();
        runtimeProbeContractCheck();
        brokenPackageDetectionCheck();
    }

    private static void environmentSanitizationCheck() {
        var env = new HashMap<String, String>();
        env.put("PYTHONPATH", "C:\\external\\site-packages");
        env.put("PYTHONHOME", "C:\\external\\python");
        env.put("PYTHONSTARTUP", "C:\\external\\startup.py");
        env.put("PATH", "C:\\Windows\\System32");

        PythonEngine.sanitizeEnvironment(env);

        require(!env.containsKey("PYTHONPATH"), "PYTHONPATH must be cleared");
        require(!env.containsKey("PYTHONHOME"), "PYTHONHOME must be cleared");
        require(!env.containsKey("PYTHONSTARTUP"), "PYTHONSTARTUP must be cleared");
        require("1".equals(env.get("PYTHONNOUSERSITE")), "PYTHONNOUSERSITE must be enabled");
        require("1".equals(env.get("PYTHONUTF8")), "PYTHONUTF8 must be enabled");
        require("utf-8".equals(env.get("PYTHONIOENCODING")), "PYTHONIOENCODING must be utf-8");
        require("1".equals(env.get("PYTHONDONTWRITEBYTECODE")), "PYTHONDONTWRITEBYTECODE must be enabled");
        require("C:\\Windows\\System32".equals(env.get("PATH")), "unrelated env vars must be preserved");
    }

    private static void runtimeProbeContractCheck() {
        require(PythonEngine.RUNTIME_CHECK.contains("RoformerLoader"),
                "runtime check must import RoformerLoader");
        require(PythonEngine.RUNTIME_CHECK.contains("BSRoformer"),
                "runtime check must import BSRoformer so beartype and rotary embeddings are verified");
    }

    private static void brokenPackageDetectionCheck() throws Exception {
        List<String> python = findPython();
        if (python == null) {
            return;
        }
        Path root = Files.createTempDirectory("trackmix-python-check-");
        try {
            Path site = root.resolve("site-packages");
            Path initFile = site.resolve("beartype/__init__.py");
            Path cacheFile = site.resolve("beartype/_util/cache/utilcachecall.py");
            Files.createDirectories(cacheFile.getParent());
            Files.writeString(initFile, "# stub\n", StandardCharsets.UTF_8);
            String cacheSource = "def callable_cached(fn):\n    return fn\n";
            Files.writeString(cacheFile, cacheSource, StandardCharsets.UTF_8);

            Path distInfo = site.resolve("beartype-0.18.5.dist-info");
            Files.createDirectories(distInfo);
            Files.writeString(distInfo.resolve("METADATA"),
                    "Metadata-Version: 2.1\nName: beartype\nVersion: 0.18.5\n", StandardCharsets.UTF_8);
            Files.writeString(distInfo.resolve("RECORD"),
                    "beartype/__init__.py,,7\n"
                            + "beartype/_util/cache/utilcachecall.py,," + cacheSource.length() + "\n"
                            + "beartype-0.18.5.dist-info/RECORD,,\n",
                    StandardCharsets.UTF_8);

            // Torch is managed separately via PyTorch wheel indexes and must not be reported here.
            Path torchDist = site.resolve("torch-2.10.0.dist-info");
            Files.createDirectories(torchDist);
            Files.writeString(torchDist.resolve("METADATA"),
                    "Metadata-Version: 2.1\nName: torch\nVersion: 2.10.0\n", StandardCharsets.UTF_8);
            Files.writeString(torchDist.resolve("RECORD"),
                    "torch/missing.py,,12\n", StandardCharsets.UTF_8);

            require(runBrokenCheck(python, site).isEmpty(),
                    "intact beartype distribution must not be reported broken");

            Files.writeString(cacheFile, "x", StandardCharsets.UTF_8);
            require(List.of("beartype==0.18.5").equals(runBrokenCheck(python, site)),
                    "truncated beartype file must be reported broken");

            Files.delete(cacheFile);
            require(List.of("beartype==0.18.5").equals(runBrokenCheck(python, site)),
                    "missing beartype._util.cache.utilcachecall must be reported broken");
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    private static List<String> runBrokenCheck(List<String> python, Path site) throws Exception {
        String script = "import sys; sys.path.insert(0, sys.argv[1])\n"
                + PythonEngine.BROKEN_PACKAGES_CHECK;
        var command = new java.util.ArrayList<>(python);
        command.add("-S");
        command.add("-c");
        command.add(script);
        command.add(site.toString());
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        require(exit == 0, "broken package check exited with " + exit + ": " + output);
        return output.lines()
                .filter(line -> line.startsWith("broken\t"))
                .map(line -> line.substring("broken\t".length()).trim())
                .toList();
    }

    private static List<String> findPython() {
        for (List<String> candidate : List.of(List.of("py", "-3.13"), List.of("python"))) {
            try {
                var command = new java.util.ArrayList<>(candidate);
                command.add("--version");
                var process = new ProcessBuilder(command).redirectErrorStream(true).start();
                process.getInputStream().readAllBytes();
                if (process.waitFor() == 0) {
                    return candidate;
                }
            } catch (IOException | InterruptedException ignored) {
                if (ignored instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
