package com.softstudio.softflash;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Pure flash-order planner shared by stock-only and all-in-one flashing. */
public final class FlashPlan {
    public interface Log {
        void log(String message);
    }

    private FlashPlan() {}

    /**
     * Build one Odin session in tar order. In all-in-one mode the stock
     * boot.img/recovery.img are deliberately skipped and replaced, last, by
     * the Magisk-patched boot and bundled TWRP. This prevents a later stock
     * recovery image from overwriting TWRP inside the same session.
     */
    public static List<Odin.FlashItem> build(List<Tar> tars, Pit pit,
                                             File patchedBoot, File twrp,
                                             Log log) throws Exception {
        boolean allInOne = patchedBoot != null || twrp != null;
        if (allInOne && (patchedBoot == null || twrp == null)) {
            throw new Exception("All-in-one plan incomplete: both the patched boot and TWRP are required.");
        }

        List<Odin.FlashItem> items = new ArrayList<>();
        boolean sawSystem = false;
        boolean sawStockBoot = false;

        for (Tar tar : tars) {
            for (Tar.Entry e : tar.entries) {
                String base = e.baseName();
                String low = base.toLowerCase(Locale.US);
                if (low.endsWith(".pit")) {
                    if (log != null) log.log("Skip " + base + " (repartitioning will not be done)");
                    continue;
                }
                boolean isLz4 = low.endsWith(".lz4");
                String plain = isLz4 ? base.substring(0, base.length() - 4) : base;
                String plainLow = plain.toLowerCase(Locale.US);
                if (plainLow.equals("system.img")) sawSystem = true;
                if (plainLow.equals("boot.img")) sawStockBoot = true;
                if (allInOne && (plainLow.equals("boot.img") || plainLow.equals("recovery.img"))) {
                    if (log != null) {
                        log.log("Skip stock " + base + " ("
                                + (plainLow.equals("boot.img") ? "Magisk patched boot" : "TWRP")
                                + " will be flashed at the end)");
                    }
                    continue;
                }
                Pit.Entry part = pit.byFlashFilename(plain);
                if (part == null) {
                    if (log != null) log.log("Skip " + base + " (no such partition in the PIT)");
                    continue;
                }
                long flashSize = e.size;
                if (isLz4) {
                    flashSize = Lz4.decompressedSize(tar.file, e.offset, e.size);
                    if (log != null) {
                        log.log("[OK] " + base + " will be LZ4-decompressed: "
                                + (e.size / (1024 * 1024)) + " MB -> "
                                + (flashSize / (1024 * 1024)) + " MB");
                    }
                }
                checkFits(flashSize, part, base, log);
                Odin.FlashItem item = new Odin.FlashItem();
                item.displayName = base;
                item.partition = part;
                item.sourceFile = tar.file;
                item.sourceOffset = e.offset;
                item.size = flashSize;
                item.lz4 = isLz4;
                item.compressedSize = e.size;
                items.add(item);
            }
        }

        if (items.isEmpty()) {
            throw new Exception("No image matching the PIT was found.");
        }
        if (allInOne) {
            if (!sawStockBoot) {
                throw new Exception("No boot.img in the stock AP. Provide a full stock firmware zip/AP.");
            }
            if (!sawSystem) {
                throw new Exception("No system.img in the stock AP. Provide a full stock firmware zip/AP.");
            }
            Pit.Entry boot = pit.byName("BOOT");
            if (boot == null) boot = pit.byFlashFilename("boot.img");
            if (boot == null) throw new Exception("No BOOT partition in the PIT!");
            Pit.Entry recovery = pit.byName("RECOVERY");
            if (recovery == null) recovery = pit.byFlashFilename("recovery.img");
            if (recovery == null) throw new Exception("No RECOVERY partition in the PIT!");

            checkFits(patchedBoot.length(), boot, "Magisk patched boot", log);
            checkFits(twrp.length(), recovery, "TWRP", log);

            Odin.FlashItem bootItem = new Odin.FlashItem();
            bootItem.displayName = "boot.img (Magisk v26.4 patched)";
            bootItem.partition = boot;
            bootItem.sourceFile = patchedBoot;
            bootItem.sourceOffset = 0;
            bootItem.size = patchedBoot.length();
            items.add(bootItem);

            Odin.FlashItem twrpItem = new Odin.FlashItem();
            twrpItem.displayName = "TWRP 3.7.1 on7xelte (bundled)";
            twrpItem.partition = recovery;
            twrpItem.sourceFile = twrp;
            twrpItem.sourceOffset = 0;
            twrpItem.size = twrp.length();
            items.add(twrpItem);

            if (log != null) {
                log.log("ALL-IN-ONE order: stock BL/AP/CP/CSC -> Magisk boot -> TWRP. "
                        + "Total " + items.size() + " partitions, one session.");
            }
        } else if (log != null) {
            log.log("A total of " + items.size() + " partitions will be flashed.");
        }
        return items;
    }


    /**
     * PUSH NOW two-stage button-less TWRP entry (Volume Up faulty device).
     * Stage 1: TWRP image to BOTH BOOT and RECOVERY -> phone auto-reboots
     * straight into TWRP from BOOT, no button hold. User Format Data in
     * TWRP, then TWRP menu Reboot > Download (no buttons).
     * Stage 2: Magisk patched boot to BOOT + TWRP to RECOVERY -> Android.
     */
    public static List<Odin.FlashItem> pushNowItems(int stage, Pit pit,
                                                    File patchedBoot, File twrp,
                                                    Log log) throws Exception {
        if (stage != 1 && stage != 2) throw new Exception("Invalid PUSH NOW stage: " + stage);
        if (twrp == null) throw new Exception("Bundled TWRP is missing.");
        if (stage == 2 && patchedBoot == null) {
            throw new Exception("Stage 2 requires the Magisk patched boot.");
        }
        Pit.Entry boot = pit.byName("BOOT");
        if (boot == null) boot = pit.byFlashFilename("boot.img");
        if (boot == null) throw new Exception("No BOOT partition in the PIT!");
        Pit.Entry recovery = pit.byName("RECOVERY");
        if (recovery == null) recovery = pit.byFlashFilename("recovery.img");
        if (recovery == null) throw new Exception("No RECOVERY partition in the PIT!");

        File bootFile = stage == 1 ? twrp : patchedBoot;
        checkFits(bootFile.length(), boot,
                stage == 1 ? "TWRP (to BOOT)" : "Magisk patched boot", log);
        checkFits(twrp.length(), recovery, "TWRP", log);

        List<Odin.FlashItem> items = new ArrayList<>();
        Odin.FlashItem bootItem = new Odin.FlashItem();
        bootItem.displayName = stage == 1
                ? "TWRP 3.7.1 on7xelte -> BOOT (Stage 1, TWRP without buttons)"
                : "boot.img (Magisk v26.4 patched, G610FDXS1CTE2)";
        bootItem.partition = boot;
        bootItem.sourceFile = bootFile;
        bootItem.sourceOffset = 0;
        bootItem.size = bootFile.length();
        items.add(bootItem);

        Odin.FlashItem twrpItem = new Odin.FlashItem();
        twrpItem.displayName = "TWRP 3.7.1 on7xelte (bundled)";
        twrpItem.partition = recovery;
        twrpItem.sourceFile = twrp;
        twrpItem.sourceOffset = 0;
        twrpItem.size = twrp.length();
        items.add(twrpItem);

        if (log != null) {
            log.log(stage == 1
                    ? "Stage 1: TWRP will be flashed to both BOOT and RECOVERY. "
                            + "On reboot the phone will boot straight into TWRP, with no button hold needed."
                    : "Stage 2: Magisk patched boot will be flashed to BOOT and TWRP to RECOVERY. "
                            + "On reboot Android will start.");
        }
        return items;
    }

    /**
     * AUTO ORANGEFOX one click: OrangeFox image to BOTH BOOT and RECOVERY
     * in one session -> phone auto-reboots straight into OrangeFox, no
     * button hold. PUSH NOW stage state is not touched.
     */
    public static List<Odin.FlashItem> orangeFoxItems(Pit pit, File orangeFox,
                                                      Log log) throws Exception {
        if (orangeFox == null) throw new Exception("Bundled OrangeFox is missing.");
        Pit.Entry boot = pit.byName("BOOT");
        if (boot == null) boot = pit.byFlashFilename("boot.img");
        if (boot == null) throw new Exception("No BOOT partition in the PIT!");
        Pit.Entry recovery = pit.byName("RECOVERY");
        if (recovery == null) recovery = pit.byFlashFilename("recovery.img");
        if (recovery == null) throw new Exception("No RECOVERY partition in the PIT!");

        checkFits(orangeFox.length(), boot, "OrangeFox (to BOOT)", log);
        checkFits(orangeFox.length(), recovery, "OrangeFox (to RECOVERY)", log);

        List<Odin.FlashItem> items = new ArrayList<>();
        Odin.FlashItem bootItem = new Odin.FlashItem();
        bootItem.displayName = "OrangeFox R11 on7xelte -> BOOT (OrangeFox without buttons)";
        bootItem.partition = boot;
        bootItem.sourceFile = orangeFox;
        bootItem.sourceOffset = 0;
        bootItem.size = orangeFox.length();
        items.add(bootItem);

        Odin.FlashItem recItem = new Odin.FlashItem();
        recItem.displayName = "OrangeFox R11 on7xelte (bundled)";
        recItem.partition = recovery;
        recItem.sourceFile = orangeFox;
        recItem.sourceOffset = 0;
        recItem.size = orangeFox.length();
        items.add(recItem);

        if (log != null) {
            log.log("AUTO ORANGEFOX: OrangeFox will be flashed to both BOOT and RECOVERY. "
                    + "On reboot the phone will boot straight into OrangeFox, with no button hold needed.");
        }
        return items;
    }

    /** Stage after a successful PUSH NOW: 1 -> 2, 2 -> 1 (flow reset). */
    public static int nextPushStage(int stage) {
        return stage == 1 ? 2 : 1;
    }

    /** Validate all-in-one stock contents before patching or opening USB. */
    public static Tar requireAllInOneAp(List<Tar> tars) throws Exception {
        return requireAllInOneAp(tars, null);
    }

    public static Tar requireAllInOneAp(List<Tar> tars, Log log) throws Exception {
        Tar ap = null;
        for (Tar tar : tars) {
            String name = tar.file.getName().toUpperCase(Locale.US);
            if (name.startsWith("AP_") || name.startsWith("AP-")) {
                ap = tar;
                break;
            }
        }
        if (ap == null) {
            for (Tar tar : tars) {
                if (findImage(tar, "boot.img") != null && findImage(tar, "system.img") != null) {
                    ap = tar;
                    break;
                }
            }
        }
        if (ap == null) {
            throw new Exception("AP file not found. Select a full stock firmware zip or BL/AP/CP/CSC.");
        }
        validateLz4(tars, log);
        if (findImage(ap, "boot.img") == null) {
            throw new Exception("boot.img not found inside the AP file. Nothing was flashed.");
        }
        if (findImage(ap, "system.img") == null) {
            throw new Exception("system.img not found inside the AP file. Provide a full stock AP. "
                    + "Nothing was flashed.");
        }
        return ap;
    }

    /** Find boot.img or boot.img.lz4 (plain preferred). */
    public static Tar.Entry findImage(Tar tar, String plainName) {
        Tar.Entry e = tar.find(plainName);
        if (e != null) return e;
        return tar.find(plainName + ".lz4");
    }

    /**
     * Pre-flash LZ4 validation: fully decompress-scan every .lz4 entry in
     * every tar (checksums verified) BEFORE the Odin session opens, so a
     * corrupt LZ4 image can never fail halfway through flashing. Sizes are
     * cached for the flash plan.
     */
    public static void validateLz4(List<Tar> tars, Log log) throws Exception {
        for (Tar tar : tars) {
            for (Tar.Entry e : tar.entries) {
                String low = e.baseName().toLowerCase(Locale.US);
                if (!low.endsWith(".lz4")) continue;
                long out;
                try {
                    out = Lz4.decompressedSize(tar.file, e.offset, e.size);
                } catch (Exception ex) {
                    throw new Exception(e.baseName() + " LZ4 check fail: "
                            + ex.getMessage() + " Nothing was flashed.");
                }
                if (log != null) {
                    log.log("[OK] " + e.baseName() + " LZ4 verified: "
                            + (e.size / (1024 * 1024)) + " MB -> "
                            + (out / (1024 * 1024)) + " MB");
                }
            }
        }
    }

    private static void checkFits(long size, Pit.Entry partition, String what, Log log)
            throws Exception {
        long cap = partition.sizeBytes();
        if (cap > 0 && size > cap) {
            throw new Exception(what + " file is larger than the partition: " + size
                    + " > " + cap + " bytes. Flashing stopped; this may be the wrong file.");
        }
        if (log != null) {
            log.log("[OK] " + what + " size check: " + (size / (1024 * 1024))
                    + " MB / partition " + (cap / (1024 * 1024)) + " MB");
        }
    }
}
