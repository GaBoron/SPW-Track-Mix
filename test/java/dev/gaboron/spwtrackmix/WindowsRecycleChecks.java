package dev.gaboron.spwtrackmix;

import java.nio.file.Files;
import java.nio.file.Path;

final class WindowsRecycleChecks {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("spw-track-mix-recycle-check-").toRealPath();
        Path file = Files.writeString(root.resolve("fixture.txt"), "test");
        WindowsRecycle.recycle(file);
        if (Files.exists(file)) {
            throw new AssertionError("The file was not recycled");
        }
        Files.writeString(root.resolve("nested.txt"), "test");
        WindowsRecycle.recycle(root);
        if (Files.exists(root)) {
            throw new AssertionError("The directory was not recycled");
        }
        System.out.println("Windows Recycle Bin file and directory operations verified.");
    }
}
