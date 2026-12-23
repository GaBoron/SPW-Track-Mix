package dev.gaboron.spwtrackmix;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;

import static dev.gaboron.spwtrackmix.WindowsFolderPicker.FORCE_FILESYSTEM;
import static dev.gaboron.spwtrackmix.WindowsFolderPicker.NO_CHANGE_DIR;
import static dev.gaboron.spwtrackmix.WindowsFolderPicker.PATH_MUST_EXIST;
import static dev.gaboron.spwtrackmix.WindowsFolderPicker.Native;
import static dev.gaboron.spwtrackmix.WindowsFolderPicker.Slot;
import static dev.gaboron.spwtrackmix.WindowsFolderPicker.check;
import static dev.gaboron.spwtrackmix.WindowsFolderPicker.createDialog;
import static dev.gaboron.spwtrackmix.WindowsFolderPicker.setInitialFolder;
import static dev.gaboron.spwtrackmix.WindowsFolderPicker.showAndGetPath;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.nio.charset.StandardCharsets.UTF_16LE;

/** Windows Common Item Dialog in file-save mode. Call on a dedicated STA thread. */
final class WindowsSaveFilePicker {
    private static final int OVERWRITE_PROMPT = 0x2;
    private static final String FILE_SAVE_CLASS = "C0B4E2F3-BA21-4773-8DBA-335EC946EB8B";
    private static final String FILE_SAVE_INTERFACE = "84BCCD23-5FDE-4CDB-AEA4-AF64B83D78AB";

    private WindowsSaveFilePicker() {}

    static Path saveFlac(long owner, Path initialDirectory, String defaultFileName) throws Throwable {
        check((int) Native.INITIALIZE.invokeExact(MemorySegment.NULL, 0x2 | 0x4), "CoInitializeEx");
        try (var arena = Arena.ofConfined(); var dialog = createDialog(arena, FILE_SAVE_CLASS, FILE_SAVE_INTERFACE)) {
            configure(dialog, arena, initialDirectory, defaultFileName);
            return showAndGetPath(dialog, arena, owner);
        } finally {
            Native.UNINITIALIZE.invokeExact();
        }
    }

    private static void configure(WindowsFolderPicker.ComObject dialog, Arena arena,
                                  Path initialDirectory, String defaultFileName) throws Throwable {
        var options = arena.allocate(JAVA_INT);
        check(dialog.call(Slot.GET_OPTIONS, options), "GetOptions");
        int flags = options.get(JAVA_INT, 0) | OVERWRITE_PROMPT | FORCE_FILESYSTEM | NO_CHANGE_DIR | PATH_MUST_EXIST;
        check(dialog.call(Slot.SET_OPTIONS, flags), "SetOptions");

        // COMDLG_FILTERSPEC { LPCWSTR pszName; LPCWSTR pszSpec; }
        var filter = arena.allocate(ADDRESS.byteSize() * 2, ADDRESS.byteAlignment());
        filter.set(ADDRESS, 0, arena.allocateFrom("FLAC 音频 (*.flac)", UTF_16LE));
        filter.set(ADDRESS, ADDRESS.byteSize(), arena.allocateFrom("*.flac", UTF_16LE));
        check(dialog.call(Slot.SET_FILE_TYPES, 1, filter), "SetFileTypes");
        check(dialog.call(Slot.SET_FILE_TYPE_INDEX, 1), "SetFileTypeIndex");
        check(dialog.call(Slot.SET_DEFAULT_EXTENSION, arena.allocateFrom("flac", UTF_16LE)), "SetDefaultExtension");
        check(dialog.call(Slot.SET_TITLE, arena.allocateFrom("导出混音结果为 FLAC", UTF_16LE)), "SetTitle");
        if (defaultFileName != null && !defaultFileName.isBlank()) {
            check(dialog.call(Slot.SET_FILE_NAME, arena.allocateFrom(defaultFileName, UTF_16LE)), "SetFileName");
        }
        setInitialFolder(dialog, arena, initialDirectory);
    }
}
