package com.softstudio.softflash;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.widget.Toast;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.OpenableColumns;
import android.system.Os;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.RSAPrivateKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Properties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.zip.ZipEntry;
import java.io.FileInputStream;
import java.util.concurrent.Executors;
import java.util.zip.ZipFile;

/**
 * SoftFlash Samsung - universal OTG flasher for Samsung Download Mode phones.
 * Host phone (this app) -> OTG -> Samsung phone in Download Mode.
 * Bundled TWRP auto-flash, own TWRP/stock tar flash, ROM zip check, PIT test.
 */
public class MainActivity extends Activity {
    private static final String ACTION_USB_PERMISSION = "com.softstudio.softflash.USB_PERMISSION";
    private static final int VID_SAMSUNG = 0x04E8;
    private static final int[] DOWNLOAD_PIDS = {0x685D, 0x6601, 0x68C3, 0x68EF, 0x4EEE, 0x4EEF};
    private static final int REQ_TWRP_FILE = 11;
    private static final int REQ_STOCK_FILES = 12;
    private static final int REQ_ROM_ZIP = 13;
    private static final int REQ_MAGISK_SAVE = 14;
    private static final int REQ_TWRP_MAGISK = 15;
    private static final int REQ_ALL_IN_ONE = 16;
    private static final int REQ_PUSH_NOW = 17;
    private static final String BUNDLED_TWRP_ASSET = "twrp-on7xelte.img";

    private UsbManager usbManager;
    private UsbDevice downloadDevice;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean busy = false;

    private TextView statusView;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progressBar;
    private Button autoFlashBtn;
    private Button pushNowBtn;
    private CheckBox rebootCheck;
    private CheckBox autoOnDetectCheck;

    private File bundledTwrpFile;
    private String bundledTwrpInfo = "";

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        usbManager = (UsbManager) getSystemService(USB_SERVICE);
        buildUi();
        registerReceivers();
        prepareBundledTwrp();
        log("SoftFlash Samsung ready. Generic Samsung flashing via OTG; one-click options are J7 Prime (SM-G610F/DS, on7xelte) only.");
        log("Make sure OEM Unlock is ON on the target phone (Settings > Developer options).");
        scanUsb(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        scanUsb(false);
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        try { unregisterReceiver(permissionReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    // ------------------------------------------------------------------ UI

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable rounded(int bg, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(radius);
        return d;
    }

    private Button button(String label, int bg) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setBackground(rounded(bg, 36));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 6, 0, 6);
        b.setLayoutParams(lp);
        b.setPadding(24, 24, 24, 24);
        return b;
    }

    private LinearLayout section(LinearLayout col, String title, String subtitle) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(0xFF171E2C, 40));
        card.setPadding(28, 24, 28, 24);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 14, 0, 0);
        card.setLayoutParams(lp);
        card.addView(text(title, 18, Color.WHITE, true));
        if (subtitle != null) {
            TextView sub = text(subtitle, 12, 0xFF9FB3C8, false);
            sub.setPadding(0, 4, 0, 10);
            card.addView(sub);
        }
        col.addView(card);
        return card;
    }

    private void buildUi() {
        ScrollView root = new ScrollView(this);
        root.setBackgroundColor(0xFF0D1119);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(28, 32, 28, 32);
        root.addView(col);

        col.addView(text("SoftFlash Samsung", 27, Color.WHITE, true));
        col.addView(text("Universal Samsung Download Mode flasher via OTG - no PC needed", 13, 0xFF9FB3C8, false));

        LinearLayout statusCard = section(col, "Device", "Connect a Samsung phone in Download Mode via OTG");
        statusView = text("Detecting phone...", 16, 0xFFFFD166, true);
        statusCard.addView(statusView);
        TextView steps = text(
                "HOW TO USE\n"
                + "1) Turn the Samsung phone off. Hold Volume Down + Home/Bixby + Power, then press Volume Up at the warning screen (Download Mode).\n"
                + "2) Connect the OTG adapter to this phone and the cable to the Samsung phone. Allow the USB permission.\n"
                + "3) Choose a flash option below. Generic options work on any Samsung model - always use files made for the connected model.\n"
                + "4) J7 Prime one-click options are only for SM-G610F/DS (on7xelte).",
                13, 0xFFD7E3F4, false);
        steps.setPadding(0, 12, 0, 4);
        statusCard.addView(steps);

        LinearLayout oneClick = section(col, "One-Click Flash - J7 Prime Only",
                "Bundled images for SM-G610F/DS (on7xelte) only. Blocked on other models.");
        pushNowBtn = button("", 0xFF16A34A);
        pushNowBtn.setTextSize(19);
        pushNowBtn.setOnClickListener(v -> pushNow());
        oneClick.addView(pushNowBtn);
        updatePushButton();
        Button orangeFoxBtn = button("AUTO ORANGEFOX - one click (no buttons)", 0xFFEA580C);
        orangeFoxBtn.setTextSize(17);
        orangeFoxBtn.setOnClickListener(v -> autoOrangeFox());
        oneClick.addView(orangeFoxBtn);
        Button resetStageBtn = button("Reset PUSH NOW stage (back to Stage 1)", 0xFF243146);
        resetStageBtn.setTextSize(12);
        resetStageBtn.setOnClickListener(v -> {
            if (busy) { log("A task is running, please wait."); return; }
            setPushStage(1);
            log("[OK] PUSH NOW stage reset: now Stage 1.");
        });
        oneClick.addView(resetStageBtn);

        LinearLayout recovery = section(col, "Recovery", "Any Samsung model with your own recovery file");
        autoFlashBtn = button("AUTO FLASH TWRP - J7 Prime bundled (permanent)", 0xFF14532D);
        autoFlashBtn.setOnClickListener(v -> confirmAutoFlash());
        recovery.addView(autoFlashBtn);
        Button ownTwrpBtn = button("Flash your own recovery file (.tar / .img)", 0xFF243146);
        ownTwrpBtn.setOnClickListener(v -> pickFiles(REQ_TWRP_FILE, false));
        recovery.addView(ownTwrpBtn);
        Button pitBtn = button("PIT Test (check phone without flashing)", 0xFF243146);
        pitBtn.setOnClickListener(v -> runPitTest());
        recovery.addView(pitBtn);

        LinearLayout rom = section(col, "ROM Flash", "Stock firmware and ROM tools for any Samsung model");
        Button allInOneBtn = button("ALL-IN-ONE: Stock + TWRP + Magisk (J7 Prime, one session)", 0xFF15803D);
        allInOneBtn.setOnClickListener(v -> confirmAllInOne());
        rom.addView(allInOneBtn);
        Button stockBtn = button("Flash stock ROM (zip or BL/AP/CP/CSC)", 0xFF243146);
        stockBtn.setOnClickListener(v -> pickFiles(REQ_STOCK_FILES, true));
        rom.addView(stockBtn);
        Button twrpMagiskBtn = button("Flash TWRP + Magisk together (J7 Prime, select stock zip)", 0xFF16A34A);
        twrpMagiskBtn.setOnClickListener(v -> confirmTwprMagisk());
        rom.addView(twrpMagiskBtn);
        Button romBtn = button("Check custom ROM zip (device assert)", 0xFF243146);
        romBtn.setOnClickListener(v -> pickFiles(REQ_ROM_ZIP, false));
        rom.addView(romBtn);

        LinearLayout tools = section(col, "Tools", "Download Mode, checks and exports");
        Button dlAgainBtn = button("Send back to Download Mode (command)", 0xFF0F766E);
        dlAgainBtn.setOnClickListener(v -> runRebootDownload());
        tools.addView(dlAgainBtn);
        Button adbBtn = button("Download Mode without buttons (via ADB)", 0xFF7C3AED);
        adbBtn.setOnClickListener(v -> adbRebootDownload());
        tools.addView(adbBtn);
        Button frpBtn = button("FRP / OEM Unlock info (read before flashing)", 0xFF7C2D12);
        frpBtn.setOnClickListener(v -> showFrpInfo());
        tools.addView(frpBtn);
        Button magiskBtn = button("Save Magisk v26.4 zip (install in recovery)", 0xFF14532D);
        magiskBtn.setOnClickListener(v -> saveMagiskZip());
        tools.addView(magiskBtn);

        LinearLayout settings = section(col, "Settings", null);
        autoOnDetectCheck = new CheckBox(this);
        autoOnDetectCheck.setText("Auto mode: start J7 TWRP flash when phone is detected");
        autoOnDetectCheck.setTextColor(0xFFD7E3F4);
        settings.addView(autoOnDetectCheck);
        rebootCheck = new CheckBox(this);
        rebootCheck.setText("Reboot phone after flashing (keep OFF for recovery)");
        rebootCheck.setTextColor(0xFFD7E3F4);
        rebootCheck.setChecked(false);
        settings.addView(rebootCheck);

        LinearLayout credits = section(col, "Credits & About", "SoftFlash Samsung v3.5 by SoftStudio");
        credits.addView(text(CREDITS_TEXT, 12, 0xFFD7E3F4, false));

        LinearLayout logCard = section(col, "Log", null);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgress(0);
        logCard.addView(progressBar);
        Button copyLogBtn = button("Copy log", 0xFF243146);
        copyLogBtn.setOnClickListener(v -> copyLogToClipboard());
        logCard.addView(copyLogBtn);
        logView = text("", 12, 0xFFC9F7C9, false);
        logView.setTextIsSelectable(true);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(12, 12, 12, 12);
        logScroll = new ScrollView(this);
        logScroll.setBackground(rounded(0xFF0B0E14, 28));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 700);
        lp.setMargins(0, 12, 0, 0);
        logScroll.setLayoutParams(lp);
        logScroll.addView(logView);
        logCard.addView(logScroll);

        setContentView(root);
    }

    private static final String CREDITS_TEXT =
            "SoftFlash is built on the work of:\n"
            + "- Heimdall by Benjamin Dobell - Odin protocol reference (MIT)\n"
            + "- Thor / samloader-rs / LOKE documentation - protocol reference\n"
            + "- Team Win Recovery Project (TWRP, GPLv3) + Batuhantrkgl on7xelte build\n"
            + "- OrangeFox Recovery team - on7xelte build (GPLv3)\n"
            + "- Magisk by topjohnwu (GPLv3)\n"
            + "- LineageOS + gonic (gonicdroid) - on7xelte ROM/repart reference\n"
            + "- Eros Flash Tool by Gabriel2392 - inspiration/reference\n"
            + "- BiTGApps / OpenGApps, MT Manager, AirFrozen - companion ROM components\n"
            + "Bundled binaries remain under their own licenses. "
            + "Flashing voids warranty (Knox) and can brick the phone. Back up first. "
            + "Use only files made for your exact model.";

    private void copyLogToClipboard() {
        String text = logView == null ? "" : logView.getText().toString();
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("SoftFlash log", text));
        }
        Toast.makeText(this, "Log copied (" + text.length() + " characters)",
                Toast.LENGTH_SHORT).show();
        log("[OK] Log copied, you can paste and send it.");
    }

    private void log(String msg) {
        runOnUiThread(() -> {
            logView.append(msg + "\n");
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void setStatus(String msg, int color) {
        runOnUiThread(() -> {
            statusView.setText(msg);
            statusView.setTextColor(color);
        });
    }

    private void setProgress(long done, long total) {
        runOnUiThread(() -> {
            if (total > 0) progressBar.setProgress((int) (done * 1000 / total));
        });
    }

    private void vibrate(long ms) {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
        } catch (Exception ignored) {}
    }

    // --------------------------------------------------------- USB detect

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                log("USB device connected, auto-detecting...");
                scanUsb(true);
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (d != null && downloadDevice != null
                        && d.getDeviceId() == downloadDevice.getDeviceId()) {
                    // Debounce: some phones/hosts send a brief detach event.
                    // Only treat as disconnected if still absent after 1.2s.
                    final int detachedId = d.getDeviceId();
                    new android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed(() -> {
                                boolean stillThere = false;
                                if (usbManager != null) {
                                    for (UsbDevice x : usbManager.getDeviceList().values()) {
                                        if (x.getDeviceId() == detachedId
                                                && isDownloadModeDevice(x)) stillThere = true;
                                    }
                                }
                                if (stillThere) {
                                    log("[OK] Connection is stable (brief detach ignored).");
                                    scanUsb(true);
                                } else if (downloadDevice != null
                                        && downloadDevice.getDeviceId() == detachedId) {
                                    downloadDevice = null;
                                    setStatus("Phone disconnected. Connect again in Download Mode.", 0xFFFFD166);
                                    log("Phone disconnected.");
                                }
                            }, 1200);
                }
            }
        }
    };

    private final BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (!ACTION_USB_PERMISSION.equals(intent.getAction())) return;
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            if (granted && d != null) {
                downloadDevice = d;
                onDeviceReady(d);
            } else {
                setStatus("USB permission was not granted. Unplug, reconnect, and tap Allow.", 0xFFFF6B6B);
                log("USB permission denied.");
            }
        }
    };

    private void registerReceivers() {
        IntentFilter f = new IntentFilter();
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, f, Context.RECEIVER_EXPORTED);
            registerReceiver(permissionReceiver, new IntentFilter(ACTION_USB_PERMISSION),
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, f);
            registerReceiver(permissionReceiver, new IntentFilter(ACTION_USB_PERMISSION));
        }
    }

    private boolean isDownloadModeDevice(UsbDevice d) {
        if (d.getVendorId() != VID_SAMSUNG) return false;
        for (int pid : DOWNLOAD_PIDS) if (d.getProductId() == pid) return true;
        return false;
    }

    private void scanUsb(boolean requestPermission) {
        if (usbManager == null) return;
        UsbDevice found = null;
        for (UsbDevice d : usbManager.getDeviceList().values()) {
            if (isDownloadModeDevice(d)) { found = d; break; }
        }
        if (found == null) {
            if (downloadDevice == null) {
                setStatus("No Samsung phone found in Download Mode. Connect via OTG (steps 1-2).", 0xFFFFD166);
            }
            return;
        }
        if (usbManager.hasPermission(found)) {
            boolean isNew = downloadDevice == null
                    || downloadDevice.getDeviceId() != found.getDeviceId();
            downloadDevice = found;
            if (isNew) onDeviceReady(found);
            else setStatus("Samsung phone ready: " + deviceLabel(found), 0xFF4ADE80);
        } else {
            setStatus("Samsung phone found! Requesting USB permission, tap Allow...", 0xFFFFD166);
            if (requestPermission) {
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pi = PendingIntent.getBroadcast(
                        this, 0, new Intent(ACTION_USB_PERMISSION), flags);
                usbManager.requestPermission(found, pi);
            }
        }
    }

    private String deviceLabel(UsbDevice d) {
        String product = "";
        try { product = d.getProductName(); } catch (Exception ignored) {}
        return String.format(Locale.US, "%04X:%04X %s",
                d.getVendorId(), d.getProductId(), product == null ? "" : product);
    }

    private void onDeviceReady(UsbDevice d) {
        setStatus("Samsung phone auto-detected: " + deviceLabel(d), 0xFF4ADE80);
        log("[OK] Auto detect: " + deviceLabel(d) + " (Download Mode)");
        vibrate(120);
        if (autoOnDetectCheck != null && autoOnDetectCheck.isChecked() && !busy) {
            log("Auto mode ON: starting J7 TWRP flash automatically...");
            startAutoFlash();
        }
    }

    private UsbDevice requireDevice() {
        // Khoniker disconnect/detect cycle-e click porleo jeno device pay:
        // Rescan repeatedly for up to 3 seconds.
        for (int i = 0; i < 10; i++) {
            scanUsb(true);
            if (downloadDevice != null) return downloadDevice;
            try { Thread.sleep(300); } catch (InterruptedException e) { break; }
        }
        return downloadDevice;
    }

    // ------------------------------------------- ADB reboot download

    private UsbInterface findAdbInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface intf = d.getInterface(i);
            if (intf.getInterfaceClass() == 255
                    && intf.getInterfaceSubclass() == 66
                    && intf.getInterfaceProtocol() == 1) {
                return intf;
            }
        }
        return null;
    }

    private void adbRebootDownload() {
        if (busy) { log("A task is running, please wait."); return; }
        UsbDevice found = null;
        UsbInterface adbIntf = null;
        if (usbManager != null) {
            for (UsbDevice d : usbManager.getDeviceList().values()) {
                if (d.getVendorId() != VID_SAMSUNG) continue;
                UsbInterface intf = findAdbInterface(d);
                if (intf != null) { found = d; adbIntf = intf; break; }
            }
        }
        if (found == null) {
            setStatus("No ADB device found. Connect the phone via OTG while Android/logo is showing; USB debugging must be ON.", 0xFFFFD166);
            log("[X] No ADB interface found. Connect via OTG while the phone is in Android/logo state.");
            log("ADB will not work with USB debugging OFF. Then a USB jig (300k resistor) is needed.");
            log("If on the warning screen, connect OTG and use PIT Test to check detection.");
            return;
        }
        if (!usbManager.hasPermission(found)) {
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(
                    this, 0, new Intent(ACTION_USB_PERMISSION), flags);
            usbManager.requestPermission(found, pi);
            log("Requesting USB permission; tap Allow, then press the button again.");
            return;
        }
        final UsbDevice device = found;
        final UsbInterface intf = adbIntf;
        busy = true;
        worker.execute(() -> {
            UsbDeviceConnection conn = null;
            try {
                log("ADB device: " + deviceLabel(device));
                conn = usbManager.openDevice(device);
                if (conn == null) throw new Exception("USB open fail.");
                if (!conn.claimInterface(intf, true)) throw new Exception("ADB interface claim fail.");
                UsbEndpoint epIn = null, epOut = null;
                for (int i = 0; i < intf.getEndpointCount(); i++) {
                    UsbEndpoint ep = intf.getEndpoint(i);
                    if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                    if (ep.getDirection() == UsbConstants.USB_DIR_IN) epIn = ep;
                    else epOut = ep;
                }
                if (epIn == null || epOut == null) throw new Exception("ADB bulk endpoint not found.");
                final UsbDeviceConnection c = conn;
                final UsbEndpoint in = epIn, out = epOut;
                Adb.Transport transport = new Adb.Transport() {
                    @Override public void write(byte[] data) throws Exception {
                        int sent = 0;
                        while (sent < data.length) {
                            int n = c.bulkTransfer(out, data, sent, data.length - sent, 10000);
                            if (n <= 0) throw new Exception("ADB write fail");
                            sent += n;
                        }
                    }
                    @Override public byte[] readExact(int n, int timeoutMs) throws Exception {
                        byte[] buf = new byte[n];
                        int got = 0;
                        long deadline = System.currentTimeMillis() + timeoutMs;
                        while (got < n) {
                            int remain = (int) (deadline - System.currentTimeMillis());
                            if (remain <= 0) throw new Exception("ADB read timeout");
                            int r = c.bulkTransfer(in, buf, got, n - got, remain);
                            if (r <= 0) throw new Exception("ADB read fail/timeout");
                            got += r;
                        }
                        return buf;
                    }
                };
                Adb adb = new Adb(transport, this::log, loadOrCreateAdbKey());
                adb.connect();
                log("Sending to Download Mode (reboot download)...");
                adb.shell("reboot download");
                setStatus("Phone is entering Download Mode. Keep OTG connected; it will auto-detect.", 0xFF4ADE80);
                log("[OK] Reboot command sent. The app will auto-detect when the Download Mode screen appears.");
                vibrate(300);
            } catch (Exception e) {
                log("[X] ADB fail: " + e.getMessage());
                log("USB debugging ON + Allow popup required. Otherwise use a USB jig (300k resistor).");
                setStatus("ADB fail. Log poro.", 0xFFFF6B6B);
            } finally {
                if (conn != null) {
                    try { conn.releaseInterface(intf); } catch (Exception ignored) {}
                    conn.close();
                }
                busy = false;
            }
        });
    }

    private KeyPair loadOrCreateAdbKey() throws Exception {
        File f = new File(getFilesDir(), "adbkey.properties");
        KeyFactory kf = KeyFactory.getInstance("RSA");
        if (f.exists()) {
            Properties p = new Properties();
            try (InputStream in = new FileInputStream(f)) { p.load(in); }
            BigInteger n = new BigInteger(p.getProperty("n"));
            BigInteger e = new BigInteger(p.getProperty("e"));
            BigInteger d = new BigInteger(p.getProperty("d"));
            return new KeyPair(kf.generatePublic(new RSAPublicKeySpec(n, e)),
                    kf.generatePrivate(new RSAPrivateKeySpec(n, d)));
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        java.security.interfaces.RSAPublicKey pub =
                (java.security.interfaces.RSAPublicKey) kp.getPublic();
        java.security.interfaces.RSAPrivateKey priv =
                (java.security.interfaces.RSAPrivateKey) kp.getPrivate();
        Properties p = new Properties();
        p.setProperty("n", pub.getModulus().toString());
        p.setProperty("e", pub.getPublicExponent().toString());
        p.setProperty("d", priv.getPrivateExponent().toString());
        try (OutputStream os = new FileOutputStream(f)) { p.store(os, "softflash adb key"); }
        return kp;
    }

    // ------------------------------------------------------ bundled TWRP

    private void prepareBundledTwrp() {
        worker.execute(() -> {
            try {
                File out = new File(getCacheDir(), BUNDLED_TWRP_ASSET);
                try (InputStream in = getAssets().open(BUNDLED_TWRP_ASSET);
                     OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[1 << 20];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                String info = "";
                try (InputStream in = getAssets().open("twrp-info.txt")) {
                    byte[] b = new byte[in.available()];
                    int read = in.read(b);
                    info = new String(b, 0, Math.max(0, read), StandardCharsets.UTF_8);
                } catch (Exception ignored) {}
                bundledTwrpInfo = info;
                if (!isBootImage(out)) {
                    log("[X] Bundled TWRP file is corrupted (no ANDROID! magic). Auto flash stopped.");
                    return;
                }
                bundledTwrpFile = out;
                log("[OK] Bundled TWRP ready: " + (out.length() / (1024 * 1024))
                        + " MB, on7xelte verified.");
            } catch (Exception e) {
                log("[X] Bundled TWRP pawa jayni: " + e.getMessage());
            }
        });
    }

    private boolean isBootImage(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] magic = new byte[8];
            return in.read(magic) == 8
                    && "ANDROID!".equals(new String(magic, StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return false;
        }
    }

    private String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new java.io.FileInputStream(f)) {
                byte[] buf = new byte[1 << 20];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "?";
        }
    }

    // ------------------------------------------------------------ actions

    private void confirmAutoFlash() {
        if (busy) { log("A task is running, please wait."); return; }
        if (bundledTwrpFile == null) {
            log("Bundled TWRP is not ready yet, try again in 2 seconds.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("AUTO FLASH TWRP — PERMANENT MODE")
                .setMessage("The J7 Prime (SM-G610F/DS) must be connected in Download Mode via OTG.\n\n"
                        + "• Permanent mode: the phone will NOT reboot after flashing. On PASS, unplug and "
                        + "go straight into TWRP. If Android boots first, stock recovery erases TWRP.\n"
                        + "• Flashing stock ROM erases TWRP - flash TWRP last.\n"
                        + "• Without OEM Unlock ON, flashing fails on FRP lock.\n"
                        + "• Knox will trip.\n"
                        + "• TWRP flash does not wipe data, but Format Data later wipes everything - back up first.\n"
                        + "• Do not move the cable while flashing.\n\n"
                        + bundledTwrpInfo)
                .setPositiveButton("Flash", (d, w) -> startAutoFlash())
                .setNegativeButton("Na", null)
                .show();
    }

    private void startAutoFlash() {
        if (busy) return;
        UsbDevice device = requireDevice();
        if (device == null) {
            setStatus("Connect the phone in Download Mode via OTG first; flashing starts after auto-detect.", 0xFFFFD166);
            log("Phone not detected. Follow steps 1-2.");
            return;
        }
        if (bundledTwrpFile == null) {
            log("Bundled TWRP is not ready.");
            return;
        }
        busy = true;
        setProgress(0, 1);
        worker.execute(() -> {
            try {
                log("SHA256: " + sha256(bundledTwrpFile));
                flashWithSession(device, pit -> {
                    requireJ7Layout(pit);
                    Pit.Entry recovery = pit.byName("RECOVERY");
                    if (recovery == null) throw new Exception("No RECOVERY partition in PIT!");
                    checkFits(bundledTwrpFile.length(), recovery, "TWRP");
                    Odin.FlashItem item = new Odin.FlashItem();
                    item.displayName = "TWRP 3.7.1 on7xelte (bundled)";
                    item.partition = recovery;
                    item.sourceFile = bundledTwrpFile;
                    item.sourceOffset = 0;
                    item.size = bundledTwrpFile.length();
                    return Collections.singletonList(item);
                }, false);
                onFlashSuccess(true);
            } catch (Exception e) {
                onFlashFailure(e);
            } finally {
                busy = false;
            }
        });
    }

    private void runRebootDownload() {
        if (busy) return;
        busy = true;
        worker.execute(() -> {
            UsbLink link = null;
            try {
                UsbDevice device = requireDevice();
                if (device == null) {
                    throw new Exception("Phone not detected. Connect via OTG in Download Mode.");
                }
                link = UsbLink.open(this, usbManager, device, this::log);
                Odin odin = new Odin(link, listener());
                odin.handshake();
                odin.beginSession();
                odin.rebootDownload();
                log("[OK] Command sent. The phone should restart back into Download Mode. "
                        + "When detected, run PIT Test / flash.");
                setStatus("Sent back to Download Mode.", 0xFF4ADE80);
                vibrate(200);
            } catch (Exception e) {
                log("[X] Download Mode command fail: " + e.getMessage());
                log("If the write fails, the command does not reach the phone. Then use buttons: "
                        + "Hold Vol Down+Home+Power, release when the screen goes black, then "
                        + "press Volume Up on the warning screen.");
                setStatus("Command failed. Enter Download Mode again with buttons.", 0xFFF87171);
            } finally {
                if (link != null) link.close();
                busy = false;
            }
        });
    }

    private void runPitTest() {
        if (busy) return;
        busy = true;
        worker.execute(() -> {
            Odin odin = null;
            UsbLink link = null;
            try {
                UsbDevice device = requireDevice();
                if (device == null) {
                    throw new Exception("Phone not detected. Connect via OTG in Download Mode.");
                }
                link = UsbLink.open(this, usbManager, device, this::log);
                odin = new Odin(link, listener());
                odin.handshake();
                odin.beginSession();
                Pit pit = odin.downloadPit();
                for (Pit.Entry e : pit.entries) {
                    log(String.format(Locale.US, "  %-14s id=%d %s %d MB",
                            e.partitionName, e.partitionId, e.flashFilename,
                            e.sizeBytes() / (1024 * 1024)));
                }
                Pit.Entry rec = pit.byName("RECOVERY");
                if (rec != null) {
                    log("[OK] RECOVERY partition: " + (rec.sizeBytes() / (1024 * 1024)) + " MB");
                }
                odin.closeSession();
                log("PIT test PASS. Enter Download Mode again (Vol Down+Home+Power, "
                        + "then Volume Up), otherwise the phone will not reply to flashing. "
                        + "Then press AUTO FLASH.");
                setStatus("PIT test PASS. Re-enter Download Mode and press AUTO FLASH.", 0xFF4ADE80);
                vibrate(200);
            } catch (Exception e) {
                log("[X] PIT test fail: " + e.getMessage());
                setStatus("PIT test failed. Check the log and re-enter Download Mode.", 0xFFFF6B6B);
            } finally {
                if (link != null) link.close();
                busy = false;
            }
        });
    }

    private interface ItemBuilder {
        List<Odin.FlashItem> build(Pit pit) throws Exception;
    }

    private Odin.Listener listener() {
        return new Odin.Listener() {
            @Override public void log(String message) { MainActivity.this.log(message); }
            @Override public void progress(long done, long total, String what) {
                setProgress(done, total);
            }
        };
    }

    private static final int REBOOT_DIALOG_HOLD = 0;   // Volume Up+Home dhore countdown
    private static final int REBOOT_IF_CHECKED = 1;    // reboot checkbox onujayi
    private static final int REBOOT_AUTO = 2;          // auto reboot, no buttons

    private void flashWithSession(UsbDevice device, ItemBuilder builder, boolean rebootDefault)
            throws Exception {
        flashWithSession(device, builder,
                rebootDefault ? REBOOT_IF_CHECKED : REBOOT_DIALOG_HOLD, null);
    }

    /** One full session: handshake -> begin -> PIT -> build items -> flash -> close/reboot. */
    private void flashWithSession(UsbDevice device, ItemBuilder builder, int rebootMode,
                                  String autoRebootMessage) throws Exception {
        UsbLink link = UsbLink.open(this, usbManager, device, this::log);
        android.os.PowerManager.WakeLock wakeLock = null;
        try {
            // Host phone ghumiye gele USB transfer theme jete pare.
            try {
                android.os.PowerManager pm = (android.os.PowerManager)
                        getSystemService(Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(
                        android.os.PowerManager.PARTIAL_WAKE_LOCK, "SoftFlash:flash");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(30 * 60 * 1000L);
            } catch (Exception ignored) {}
            Odin odin = new Odin(link, listener());
            odin.handshake();
            odin.beginSession();
            Pit pit = odin.downloadPit();
            List<Odin.FlashItem> items = builder.build(pit);
            if (items.isEmpty()) throw new Exception("No file to flash.");
            odin.flashItems(items);
            // TWRP path rebootDefault=false: never reboot, so Android
            // cannot boot and let stock recovery erase TWRP (permanent mode).
            boolean reboot = rebootMode == REBOOT_IF_CHECKED && rebootCheck.isChecked();
            if (rebootMode == REBOOT_AUTO) {
                // No buttons: short countdown, then reboot command.
                // Stage 1: TWRP in BOOT, phone boots straight to TWRP;
                // Stage 2: Magisk boot, Android boots.
                log("[OK] Flash PASS. Auto-reboot in 5 seconds, no buttons needed.");
                java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                final boolean[] goReboot = {false};
                final AlertDialog[] dlg = new AlertDialog[1];
                runOnUiThread(() -> {
                    dlg[0] = new AlertDialog.Builder(this)
                        .setTitle("Flash PASS! Auto reboot hocche...")
                        .setMessage(autoRebootMessage != null ? autoRebootMessage
                                : "The phone will reboot by itself in 5 seconds. No buttons needed.")
                        .setPositiveButton("Reboot now", (d, w) -> {
                            goReboot[0] = true;
                            latch.countDown();
                        })
                        .setNegativeButton("Cancel reboot", (d, w) -> latch.countDown())
                        .setCancelable(false)
                        .show();
                    new android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed(() -> {
                                if (latch.getCount() > 0) {
                                    goReboot[0] = true;
                                    if (dlg[0] != null) dlg[0].dismiss();
                                    latch.countDown();
                                }
                            }, 5000);
                });
                latch.await(180, java.util.concurrent.TimeUnit.SECONDS);
                if (goReboot[0]) {
                    log("Sending auto-reboot command (no buttons)...");
                    odin.rebootDevice();
                } else {
                    odin.closeSession();
                }
            } else if (rebootMode == REBOOT_DIALOG_HOLD) {
                log("[OK] Permanent mode: Android will not boot, TWRP will not be erased.");
                // Volume Down combo charai TWRP: user Volume Up + Home dhore
                // held, app sends reboot, phone boots straight to recovery.
                java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                final boolean[] goReboot = {false};
                final AlertDialog[] dlg = new AlertDialog[1];
                runOnUiThread(() -> {
                    dlg[0] = new AlertDialog.Builder(this)
                        .setTitle("Flash PASS! Going to TWRP...")
                        .setMessage("Hold Volume Up + Home on the phone "
                                + "(no Power, no Volume Down).\n\n"
                                + "In 12 seconds the app sends the reboot command. The phone restarts "
                                + "straight into TWRP; Android will not boot, "
                                + "so TWRP will not be erased.\n\n"
                                + "Release the buttons when the TWRP screen appears.")
                        .setPositiveButton("Reboot now", (d, w) -> {
                            goReboot[0] = true;
                            latch.countDown();
                        })
                        .setNegativeButton("Cancel reboot", (d, w) -> latch.countDown())
                        .setCancelable(false)
                        .show();
                    new android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed(() -> {
                                if (latch.getCount() > 0) {
                                    goReboot[0] = true;
                                    if (dlg[0] != null) dlg[0].dismiss();
                                    latch.countDown();
                                }
                            }, 12000);
                });
                latch.await(180, java.util.concurrent.TimeUnit.SECONDS);
                if (goReboot[0]) {
                    log("Volume Up + Home dhora obosthay reboot command dicchi...");
                    odin.rebootDevice();
                } else {
                    odin.closeSession();
                }
            } else if (reboot) odin.rebootDevice();
            else odin.closeSession();
        } finally {
            if (wakeLock != null && wakeLock.isHeld()) {
                try { wakeLock.release(); } catch (Exception ignored) {}
            }
            link.close();
        }
    }

    private void checkFits(long size, Pit.Entry partition, String what) throws Exception {
        long cap = partition.sizeBytes();
        if (cap > 0 && size > cap) {
            throw new Exception(what + " file is larger than the partition: " + size
                    + " > " + cap + " bytes. Flash stopped; this may be the wrong file.");
        }
        log("[OK] " + what + " size check: " + (size / (1024 * 1024)) + " MB / partition "
                + (cap / (1024 * 1024)) + " MB");
    }

    private void onFlashSuccess(boolean twrp) {
        onFlashSuccess(twrp, false);
    }

    private void onFlashSuccess(boolean twrp, boolean magiskInstalled) {
        setProgress(1, 1);
        vibrate(400);
        if (twrp) {
            setStatus("PASS! Unplug and hold Volume Up + Home + Power to enter TWRP.", 0xFF4ADE80);
            log("=== PASS ===");
            if (magiskInstalled) log("[OK] TWRP + Magisk patched boot flashed together.");
            log("1) Hold Volume Up + Home and tap Reboot in the dialog.");
            log("2) When the TWRP screen appears, release buttons and unplug.");
            log("4) On the first TWRP screen, swipe 'Swipe to Allow Modifications'.");
            log("5) Wipe > Format Data > yes (wipes all data).");
            if (magiskInstalled) {
                log("6) Magisk is already installed (patched boot). No zip install needed.");
                log("7) Reboot System. When Android boots, install the Magisk app.");
            } else {
                log("6) Install > Magisk-v26.4.zip (from SD card) > swipe. Root done, TWRP stays permanent.");
                log("7) Then Install the ROM zip, or Reboot System.");
            }
            log("If Android boots first, stock recovery will erase TWRP!");
            final String step6 = magiskInstalled
                    ? "6) Magisk is already installed, no zip install needed.\n"
                            + "7) Reboot System. When Android boots, install the Magisk app.\n\n"
                    : "6) Install > Magisk-v26.4.zip > swipe (root + TWRP permanent).\n"
                            + "7) Reboot System.\n\n";
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle(magiskInstalled
                            ? "PASS! TWRP + Magisk done, enter TWRP now"
                            : "PASS! Enter TWRP now")
                    .setMessage("1) When the TWRP screen appears, release buttons and unplug.\n"
                            + "2) Swipe to Allow Modifications.\n"
                            + "3) Wipe > Format Data > yes.\n"
                            + step6
                            + "If Android boots first, TWRP will be erased!")
                    .setPositiveButton("Got it", null)
                    .show());
        } else {
            setStatus("PASS! Flash complete.", 0xFF4ADE80);
            log("=== PASS === Flash complete.");
        }
    }

    private void onFlashFailure(Exception e) {
        setStatus("Flash fail: " + e.getMessage(), 0xFFFF6B6B);
        log("[X] Flash fail: " + e.getMessage());
        log("The phone is not bricked if Download Mode appears. Check the cable, re-enter Download Mode and "
                + "run PIT Test. If OEM Unlock is OFF, turn it ON first.");
        vibrate(600);
    }

    // ---------------------------------------------------------- file pick

    private void saveMagiskZip() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, "Magisk-v26.4.zip");
        startActivityForResult(intent, REQ_MAGISK_SAVE);
        log("Choose where to save the Magisk zip. Keep it on SD card; Format Data wipes internal storage.");
    }

    private void writeMagiskZip(Uri uri) {
        worker.execute(() -> {
            try (InputStream in = getAssets().open("magisk-v26.4.zip");
                 OutputStream out = getContentResolver().openOutputStream(uri)) {
                byte[] buf = new byte[1 << 20];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                log("[OK] Magisk-v26.4.zip saved. Keep it on the phone SD card.");
                log("In TWRP: Install > Magisk-v26.4.zip > swipe. Root + permanent TWRP.");
                setStatus("Magisk zip saved. Keep on SD card and install in TWRP.", 0xFF4ADE80);
            } catch (Exception e) {
                log("[X] Magisk save fail: " + e.getMessage());
            }
        });
    }

    private void pickFiles(int request, boolean multiple) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if (multiple) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(intent, request);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                uris.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        if (requestCode == REQ_TWRP_FILE) handleOwnTwrp(uris.get(0));
        else if (requestCode == REQ_STOCK_FILES) handleStock(uris);
        else if (requestCode == REQ_ROM_ZIP) handleRomZip(uris.get(0));
        else if (requestCode == REQ_MAGISK_SAVE) writeMagiskZip(uris.get(0));
        else if (requestCode == REQ_TWRP_MAGISK || requestCode == REQ_PUSH_NOW) {
            savePushZip(uris.get(0));
            handleTwprMagisk(uris.get(0));
        }
        else if (requestCode == REQ_ALL_IN_ONE) handleAllInOne(uris);
    }

    private File copyUriToCache(Uri uri) throws Exception {
        String name = "picked-file";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) name = c.getString(idx);
            }
        }
        File out = new File(getCacheDir(), name.replaceAll("[^A-Za-z0-9._-]", "_"));
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(out)) {
            if (in == null) throw new Exception("Could not open file");
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        return out;
    }

    /**
     * Generic flows work on any Samsung model: never block by filename.
     * Warn only - the user must use files made for the connected model.
     * Bundled J7 images are guarded separately by model/partition checks.
     */
    private String codenameBlockReason(String filename) {
        log("[!] Make sure this file is made for the connected Samsung model: " + filename);
        return null;
    }

    /** Bundled J7 images: block when partition layout does not match J7 Prime. */
    private void requireJ7Layout(Pit pit) throws Exception {
        Pit.Entry boot = pit.byName("BOOT");
        Pit.Entry recovery = pit.byName("RECOVERY");
        if (boot == null || recovery == null) {
            throw new Exception("BOOT/RECOVERY partition not found. Bundled J7 flash blocked.");
        }
        long bootMb = boot.sizeBytes() / (1024 * 1024);
        long recMb = recovery.sizeBytes() / (1024 * 1024);
        if (bootMb != 32 || recMb != 38) {
            throw new Exception("WARNING: partition layout (BOOT " + bootMb + " MB, RECOVERY "
                    + recMb + " MB) does not match J7 Prime SM-G610F (32/38 MB). "
                    + "Bundled J7 images blocked - use your own recovery file for this model.");
        }
        log("[OK] J7 Prime layout verified (BOOT 32 MB, RECOVERY 38 MB, project "
                + pit.projectName + ").");
    }

    private void handleOwnTwrp(Uri uri) {
        if (busy) return;
        busy = true;
        worker.execute(() -> {
            try {
                File picked = copyUriToCache(uri);
                String block = codenameBlockReason(picked.getName());
                if (block != null) throw new Exception(block);
                File img = extractRecoveryImage(picked);
                if (!isBootImage(img)) throw new Exception("This is not a recovery image (no ANDROID! magic).");
                log("[OK] TWRP file check pass: " + picked.getName());
                UsbDevice device = requireDevice();
                if (device == null) throw new Exception("Phone not detected. Connect via OTG in Download Mode.");
                flashWithSession(device, pit -> {
                    Pit.Entry recovery = pit.byName("RECOVERY");
                    if (recovery == null) throw new Exception("No RECOVERY in PIT");
                    checkFits(img.length(), recovery, "TWRP");
                    Odin.FlashItem item = new Odin.FlashItem();
                    item.displayName = picked.getName();
                    item.partition = recovery;
                    item.sourceFile = img;
                    item.size = img.length();
                    return Collections.singletonList(item);
                }, false);
                onFlashSuccess(true);
            } catch (Exception e) {
                onFlashFailure(e);
            } finally {
                busy = false;
            }
        });
    }

    private File extractRecoveryImage(File picked) throws Exception {
        String low = picked.getName().toLowerCase(Locale.US);
        if (low.endsWith(".img")) return picked;
        if (low.endsWith(".img.lz4")) {
            File out = new File(getCacheDir(), "recovery-extracted.img");
            log("Decompressing recovery LZ4...");
            Lz4.extractToFile(picked, 0, picked.length(), out, 96L * 1024 * 1024);
            return out;
        }
        if (Tar.looksLikeTar(picked)) {
            Tar tar = Tar.open(picked);
            Boolean md5 = tar.verifyMd5Trailer();
            if (Boolean.FALSE.equals(md5)) throw new Exception("MD5 mismatch - file corrupted, download again.");
            if (Boolean.TRUE.equals(md5)) log("[OK] .tar.md5 checksum verified.");
            Tar.Entry entry = FlashPlan.findImage(tar, "recovery.img");
            if (entry == null) {
                for (Tar.Entry e : tar.entries) {
                    String b = e.baseName().toLowerCase(Locale.US);
                    if (b.endsWith(".img") || b.endsWith(".img.lz4")) { entry = e; break; }
                }
            }
            if (entry == null) throw new Exception("No recovery.img inside the tar.");
            File out = new File(getCacheDir(), "recovery-extracted.img");
            if (entry.baseName().toLowerCase(Locale.US).endsWith(".lz4")) {
                log("Decompressing recovery.img.lz4...");
                Lz4.extractToFile(tar.file, entry.offset, entry.size, out,
                        96L * 1024 * 1024);
            } else {
                byte[] data = tar.readEntry(entry, 96L * 1024 * 1024);
                try (OutputStream os = new FileOutputStream(out)) { os.write(data); }
            }
            return out;
        }
        throw new Exception("Recovery file must be .img / .img.lz4 / .tar / .tar.md5.");
    }

    // ------------------------------------------ TWRP + Magisk one session

    private void savePushZip(Uri uri) {
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {}
        getSharedPreferences("softflash", MODE_PRIVATE).edit()
                .putString("push_zip_uri", uri.toString()).apply();
        log("[OK] Stock zip saved. Next time PUSH NOW is one click.");
    }

    // ------------------------------------------ PUSH NOW two-stage (no buttons)

    private int pushStage() {
        int stage = getSharedPreferences("softflash", MODE_PRIVATE).getInt("push_stage", 1);
        return stage == 2 ? 2 : 1;
    }

    private void setPushStage(int stage) {
        getSharedPreferences("softflash", MODE_PRIVATE).edit()
                .putInt("push_stage", stage).apply();
        updatePushButton();
    }

    private void updatePushButton() {
        if (pushNowBtn == null) return;
        int stage = pushStage();
        runOnUiThread(() -> pushNowBtn.setText(stage == 1
                ? "PUSH NOW Stage 1 - TWRP AUTO (no buttons)"
                : "PUSH NOW Stage 2 - Magisk + Android AUTO"));
    }

    /**
     * One click, no file picker, no button hold (Volume Up faulty).
     * Stage 1: TWRP -> BOOT + RECOVERY, auto-reboot straight into TWRP.
     * Stage 2: Magisk patched boot -> BOOT + TWRP -> RECOVERY, auto-reboot
     * to Android, then stage resets to 1.
     */
    private void pushNow() {
        if (busy) { log("A task is running, please wait."); return; }
        if (bundledTwrpFile == null) {
            log("Bundled TWRP is not ready yet, try again in 2 seconds.");
            return;
        }
        final int stage = pushStage();
        busy = true;
        worker.execute(() -> {
            try {
                File patchedBoot = null;
                if (stage == 1) {
                    log("PUSH NOW Stage 1: TWRP will flash to both BOOT + RECOVERY. "
                            + "On reboot the phone goes straight to TWRP, no buttons needed.");
                } else {
                    log("PUSH NOW Stage 2: bundled Magisk patched boot "
                            + "(build G610FDXS1CTE2) + TWRP flash starting...");
                    patchedBoot = new File(getCacheDir(), "patched-boot-G610FDXS1CTE2.img");
                    try (java.io.InputStream in = getAssets().open("patched-boot-G610FDXS1CTE2.img");
                         java.io.FileOutputStream out = new java.io.FileOutputStream(patchedBoot)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    if (!isBootImage(patchedBoot)) {
                        throw new Exception("Bundled patched boot is invalid (no ANDROID! magic).");
                    }
                    log("[OK] Bundled Magisk patched boot ready: "
                            + (patchedBoot.length() / 1024) + " KB, SHA256: " + sha256(patchedBoot));
                }
                UsbDevice device = requireDevice();
                if (device == null) {
                    throw new Exception("Phone not detected. Connect via OTG in Download Mode, "
                            + "press PUSH NOW again when detected.");
                }
                final File bootFile = patchedBoot;
                String autoMsg = stage == 1
                        ? "Stage 1 PASS! In 5 seconds the phone reboots straight "
                                + "into TWRP. No buttons needed.\n\n"
                                + "In TWRP: Swipe to Allow Modifications > Wipe > "
                                + "Format Data > yes.\n"
                                + "Then TWRP menu Reboot > Download, connect OTG and "
                                + "press PUSH NOW (Stage 2) again."
                        : "Stage 2 PASS! In 5 seconds the phone reboots straight "
                                + "into Android. No buttons needed.\n\n"
                                + "When Android boots, install the Magisk app. "
                                + "TWRP stays in RECOVERY.";
                flashWithSession(device,
                        pit -> { requireJ7Layout(pit);
                            return FlashPlan.pushNowItems(stage, pit, bootFile,
                                bundledTwrpFile, this::log); },
                        REBOOT_AUTO, autoMsg);
                setPushStage(FlashPlan.nextPushStage(stage));
                onPushStageSuccess(stage);
            } catch (Exception e) {
                onFlashFailure(e);
                log("PUSH NOW stage " + stage + " unchanged. Fix the issue and press PUSH NOW again.");
            } finally {
                busy = false;
            }
        });
    }

    /**
     * AUTO ORANGEFOX: one click, OrangeFox -> BOOT + RECOVERY, 5s countdown
     * auto-reboot straight into OrangeFox. PUSH NOW stage untouched.
     */
    private void autoOrangeFox() {
        if (busy) { log("A task is running, please wait."); return; }
        busy = true;
        worker.execute(() -> {
            try {
                log("AUTO ORANGEFOX: bundled OrangeFox R11 (on7xelte) "
                        + "will flash to both BOOT + RECOVERY. On reboot the phone "
                        + "goes straight to OrangeFox, no buttons needed.");
                File fox = new File(getCacheDir(), "orangefox-on7xelte.img");
                try (java.io.InputStream in = getAssets().open("orangefox-on7xelte.img");
                     java.io.FileOutputStream out = new java.io.FileOutputStream(fox)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                if (!isBootImage(fox)) {
                    throw new Exception("Bundled OrangeFox is invalid (no ANDROID! magic).");
                }
                log("[OK] Bundled OrangeFox ready: " + (fox.length() / (1024 * 1024))
                        + " MB, SHA256: " + sha256(fox));
                UsbDevice device = requireDevice();
                if (device == null) {
                    throw new Exception("Phone not detected. Connect via OTG in Download Mode, "
                            + "press AUTO ORANGEFOX again when detected.");
                }
                String autoMsg = "OrangeFox PASS! In 5 seconds the phone reboots straight "
                        + "into OrangeFox. No buttons needed.\n\n"
                        + "In OrangeFox: Wipe > Format Data > yes, then "
                        + "flash the ROM zip.";
                flashWithSession(device,
                        pit -> { requireJ7Layout(pit);
                            return FlashPlan.orangeFoxItems(pit, fox, this::log); },
                        REBOOT_AUTO, autoMsg);
                setProgress(1, 1);
                vibrate(400);
                setStatus("OrangeFox PASS! Phone will boot into OrangeFox by itself.", 0xFF4ADE80);
                log("=== PASS AUTO ORANGEFOX ===");
                log("OrangeFox will boot. Format Data > yes, then flash the ROM zip.");
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("OrangeFox PASS! Going to OrangeFox")
                        .setMessage("Phone boots into OrangeFox by itself, no buttons needed.\n\n"
                                + "1) Wipe > Format Data > yes.\n"
                                + "2) SoftLite18 zip flash.\n"
                                + "3) Reboot System.")
                        .setPositiveButton("Got it", null)
                        .show());
            } catch (Exception e) {
                onFlashFailure(e);
                log("AUTO ORANGEFOX failed. Fix the issue and press again.");
            } finally {
                busy = false;
            }
        });
    }

    private void onPushStageSuccess(int stage) {
        setProgress(1, 1);
        vibrate(400);
        if (stage == 1) {
            setStatus("Stage 1 PASS! Phone boots into TWRP by itself. Format Data.", 0xFF4ADE80);
            log("=== PASS Stage 1 ===");
            log("Stage 1: TWRP will boot, Format Data, then from TWRP "
                    + "Reboot > Download, then PUSH NOW (Stage 2) again.");
            log("1) When the TWRP screen appears, unplug. No buttons needed.");
            log("2) Swipe to Allow Modifications.");
            log("3) Wipe > Format Data > yes (wipes all data).");
            log("4) TWRP menu Reboot > Download (no buttons).");
            log("5) Connect OTG and press PUSH NOW Stage 2.");
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("Stage 1 PASS! Going to TWRP")
                    .setMessage("Phone boots into TWRP by itself, no buttons needed.\n\n"
                            + "1) Swipe to Allow Modifications.\n"
                            + "2) Wipe > Format Data > yes.\n"
                            + "3) TWRP menu Reboot > Download.\n"
                            + "4) Connect OTG and press PUSH NOW Stage 2.")
                    .setPositiveButton("Got it", null)
                    .show());
        } else {
            setStatus("Stage 2 PASS! Phone boots into Android by itself. Magisk ready.", 0xFF4ADE80);
            log("=== PASS Stage 2 ===");
            log("[OK] Magisk patched boot + TWRP flashed. Stage reset: Stage 1.");
            log("When Android boots, install the Magisk app.");
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("Stage 2 PASS! Going to Android")
                    .setMessage("Phone boots into Android by itself, no buttons needed.\n\n"
                            + "Magisk root ready, TWRP stays in RECOVERY. "
                            + "When Android boots, install the Magisk app.")
                    .setPositiveButton("Got it", null)
                    .show());
        }
    }

    private void confirmTwprMagisk() {
        if (busy) { log("A task is running, please wait."); return; }
        if (bundledTwrpFile == null) {
            log("Bundled TWRP is not ready yet, try again in 2 seconds.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("TWRP + Magisk together? (J7 Prime only)")
                .setMessage("Select the stock firmware zip (or AP .tar). The app extracts boot.img "
                        + "patches it with Magisk v26.4, then in one session "
                        + "flashes patched boot + TWRP. OTG must be connected in Download Mode.\n\n"
                        + "• Without OEM Unlock ON, flashing will fail.\n"
                        + "• If patching fails, nothing is flashed.\n"
                        + "• No reboot after flashing. Go straight to TWRP and Format Data.\n"
                        + "• Stock ROM must already be flashed, otherwise boot will not match.")
                .setPositiveButton("Select zip", (d, w) -> pickFiles(REQ_TWRP_MAGISK, false))
                .setNegativeButton("Na", null)
                .show();
    }

    private void handleTwprMagisk(Uri uri) {
        if (busy) return;
        busy = true;
        worker.execute(() -> {
            try {
                if (bundledTwrpFile == null) {
                    throw new Exception("Bundled TWRP is not ready. Reopen the app.");
                }
                File picked = copyUriToCache(uri);
                String block = codenameBlockReason(picked.getName());
                if (block != null) throw new Exception(block);
                File stockBoot = extractStockBootImage(picked);
                if (!isBootImage(stockBoot)) {
                    throw new Exception("boot.img is invalid (no ANDROID! magic). Check the stock zip.");
                }
                log("[OK] Stock boot.img: " + (stockBoot.length() / 1024) + " KB");
                File patchedBoot = patchBootWithMagisk(stockBoot);
                if (!isBootImage(patchedBoot)) {
                    throw new Exception("Patched boot.img is invalid (no ANDROID! magic). Flash stopped.");
                }
                log("[OK] Magisk patched boot ready: " + (patchedBoot.length() / 1024)
                        + " KB, SHA256: " + sha256(patchedBoot));
                UsbDevice device = requireDevice();
                if (device == null) {
                    throw new Exception("Phone not detected. Connect via OTG in Download Mode. "
                            + "Patched boot is ready; just try again.");
                }
                flashWithSession(device, pit -> {
                    requireJ7Layout(pit);
                    Pit.Entry boot = pit.byName("BOOT");
                    if (boot == null) boot = pit.byFlashFilename("boot.img");
                    if (boot == null) throw new Exception("No BOOT partition in PIT!");
                    Pit.Entry recovery = pit.byName("RECOVERY");
                    if (recovery == null) throw new Exception("No RECOVERY partition in PIT!");
                    checkFits(patchedBoot.length(), boot, "Magisk patched boot");
                    checkFits(bundledTwrpFile.length(), recovery, "TWRP");
                    List<Odin.FlashItem> items = new ArrayList<>();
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
                    twrpItem.sourceFile = bundledTwrpFile;
                    twrpItem.sourceOffset = 0;
                    twrpItem.size = bundledTwrpFile.length();
                    items.add(twrpItem);
                    log("BOOT (Magisk) + RECOVERY (TWRP) will flash in one session.");
                    return items;
                }, false);
                onFlashSuccess(true, true);
            } catch (Exception e) {
                onFlashFailure(e);
            } finally {
                busy = false;
            }
        });
    }

    /** Stock zip -> AP tar -> boot.img, or AP tar directly. */
    private File extractStockBootImage(File picked) throws Exception {
        File apTar = null;
        String low = picked.getName().toLowerCase(Locale.US);
        if (low.endsWith(".zip")) {
            log("Extracting AP file from stock zip...");
            for (File f : extractStockZip(picked)) {
                if (f.getName().toUpperCase(Locale.US).startsWith("AP_")) { apTar = f; break; }
            }
            if (apTar == null) {
                throw new Exception("No AP_ file inside the zip. Is this a stock firmware zip?");
            }
        } else if (Tar.looksLikeTar(picked)) {
            apTar = picked;
        } else {
            throw new Exception("Provide a stock firmware zip or AP .tar.md5 file.");
        }
        String block = codenameBlockReason(apTar.getName());
        if (block != null) throw new Exception(block);
        Tar tar = Tar.open(apTar);
        Boolean md5 = tar.verifyMd5Trailer();
        if (Boolean.FALSE.equals(md5)) {
            throw new Exception(apTar.getName() + " MD5 mismatch — corrupted download.");
        }
        if (Boolean.TRUE.equals(md5)) log("[OK] " + apTar.getName() + " checksum verified.");
        return extractBootFromApTar(tar);
    }

    private File extractBootFromApTar(Tar tar) throws Exception {
        Tar.Entry entry = FlashPlan.findImage(tar, "boot.img");
        if (entry == null) {
            throw new Exception("No boot.img / boot.img.lz4 inside the AP file.");
        }
        File out = new File(getCacheDir(), "stock-boot.img");
        if (entry.baseName().toLowerCase(Locale.US).endsWith(".lz4")) {
            log("Decompressing boot.img.lz4...");
            Lz4.extractToFile(tar.file, entry.offset, entry.size, out,
                    96L * 1024 * 1024);
        } else {
            byte[] data = tar.readEntry(entry, 96L * 1024 * 1024);
            try (OutputStream os = new FileOutputStream(out)) { os.write(data); }
        }
        return out;
    }

    /**
     * Run Magisk's own boot_patch.sh on the host phone. Binaries live in
     * nativeLibraryDir (executable); magiskbin holds scripts + symlinks to
     * them, because filesDir itself is noexec for targetSdk 29+.
     */
    private File patchBootWithMagisk(File stockBoot) throws Exception {
        File dir = new File(getFilesDir(), "magiskbin");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("magiskbin folder banano jayni.");
        // Clear previous run output so an old new-boot.img is never flashed by mistake.
        String[] stale = {"new-boot.img", "stock_boot.img", "ramdisk.cpio", "kernel",
                "dtb", "kernel_dtb", "extra", "second", "recovery_dtbo", "config",
                "config.orig", "magisk64.xz", "magisk32.xz", "stub.xz", "boot.img"};
        for (String s : stale) {
            File f = new File(dir, s);
            if (f.exists()) f.delete();
        }
        copyAssetTo("magisk/boot_patch.sh", new File(dir, "boot_patch.sh"));
        copyAssetTo("magisk/util_functions.sh", new File(dir, "util_functions.sh"));
        copyAssetTo("magisk/stub.apk", new File(dir, "stub.apk"));
        String nativeDir = getApplicationInfo().nativeLibraryDir;
        String[][] libs = {
                {"libmagiskboot.so", "magiskboot"},
                {"libmagiskinit.so", "magiskinit"},
                {"libmagisk64.so", "magisk64"},
                {"libmagiskpolicy.so", "magiskpolicy"},
                {"libbusybox.so", "busybox"},
        };
        for (String[] pair : libs) {
            File src = new File(nativeDir, pair[0]);
            if (!src.exists()) {
                throw new Exception("Magisk binary not found: " + pair[0]
                        + ". Host phone must be arm64; reinstall the app.");
            }
            File link = new File(dir, pair[1]);
            if (link.exists()) link.delete();
            try {
                Os.symlink(src.getAbsolutePath(), link.getAbsolutePath());
            } catch (Exception e) {
                log("[!] Symlink failed (" + pair[1] + "), copying instead. "
                        + "If exec fails it will show in the log.");
                copyFileTo(src, link);
                link.setExecutable(true, false);
            }
        }
        copyFileTo(stockBoot, new File(dir, "boot.img"));
        log("Magisk boot patch running (boot_patch.sh)...");
        ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "./boot_patch.sh", "boot.img");
        pb.directory(dir);
        pb.redirectErrorStream(true);
        pb.environment().put("BOOTMODE", "true");
        pb.environment().put("KEEPVERITY", "false");
        pb.environment().put("KEEPFORCEENCRYPT", "false");
        pb.environment().put("PATCHVBMETAFLAG", "false");
        pb.environment().put("RECOVERYMODE", "false");
        pb.environment().put("LEGACYSAR", "false");
        pb.environment().put("MAGISKBIN", dir.getAbsolutePath());
        pb.environment().put("PATH", dir.getAbsolutePath() + ":/system/bin:/system/xbin");
        Process proc = pb.start();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.trim().isEmpty()) log("[Magisk] " + line);
            }
        }
        int exit = proc.waitFor();
        File out = new File(dir, "new-boot.img");
        if (exit != 0 || !out.exists() || out.length() == 0) {
            throw new Exception("Magisk boot patch fail (exit " + exit + "). "
                    + "Nothing was flashed. Check the [Magisk] lines in the log.");
        }
        log("[OK] Boot patch PASS.");
        return out;
    }

    private void copyAssetTo(String asset, File dest) throws Exception {
        try (InputStream in = getAssets().open(asset);
             OutputStream os = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    private void copyFileTo(File src, File dest) throws Exception {
        try (InputStream in = new FileInputStream(src);
             OutputStream os = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    // ------------------------------------- Stock + TWRP + Magisk one session

    private void confirmAllInOne() {
        if (busy) { log("A task is running, please wait."); return; }
        if (bundledTwrpFile == null) {
            log("Bundled TWRP is not ready yet, try again in 2 seconds.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("ALL-IN-ONE: Stock + TWRP + Magisk?")
                .setMessage("Select the full stock firmware zip (or BL/AP/CP/CSC together). "
                        + "Flashing happens in one Download Mode session:\n"
                        + "1) Stock BL/AP/CP/CSC\n"
                        + "2) Magisk v26.4 patched boot\n"
                        + "3) TWRP 3.7.1\n\n"
                        + "• Stock boot/recovery are skipped; patched boot + TWRP go last.\n"
                        + "• OEM Unlock must be ON and FRP LOCK OFF.\n"
                        + "• If patch/file checks fail, nothing is flashed.\n"
                        + "• No reboot after flashing. Go straight to TWRP and Format Data.\n"
                        + "• If the zip has both CSC + HOME_CSC, CSC is used: old ROM/data "
                        + "wiped for a fresh start.\n"
                        + "• LZ4 firmware (sboot.bin.lz4, system.img.lz4) supported.")
                .setPositiveButton("Select stock zip", (d, w) -> pickFiles(REQ_ALL_IN_ONE, true))
                .setNegativeButton("Na", null)
                .show();
    }

    private void handleAllInOne(List<Uri> uris) {
        if (busy) return;
        busy = true;
        worker.execute(() -> {
            try {
                if (bundledTwrpFile == null) {
                    throw new Exception("Bundled TWRP is not ready. Reopen the app.");
                }
                List<Tar> tars = collectStockTars(uris);
                Tar ap = FlashPlan.requireAllInOneAp(tars, this::log);
                boolean hasBl = false, hasCp = false, hasCsc = false;
                for (Tar t : tars) {
                    String n = t.file.getName().toUpperCase(Locale.US);
                    log("[OK] Stock file: " + t.file.getName());
                    if (n.startsWith("BL_") || n.startsWith("BL-")) hasBl = true;
                    if (n.startsWith("CP_") || n.startsWith("CP-")) hasCp = true;
                    if (n.startsWith("CSC_") || n.startsWith("CSC-")
                            || n.startsWith("HOME_CSC")) hasCsc = true;
                }
                if (!hasBl || !hasCp || !hasCsc) {
                    log("[!] Full package is missing some of BL/CP/CSC (BL=" + hasBl
                            + ", CP=" + hasCp + ", CSC=" + hasCsc
                            + "). Only the selected stock files will flash.");
                }
                File stockBoot = extractBootFromApTar(ap);
                if (!isBootImage(stockBoot)) {
                    throw new Exception("boot.img is invalid (no ANDROID! magic). Check the stock zip.");
                }
                log("[OK] Stock boot.img: " + (stockBoot.length() / 1024) + " KB");
                File patchedBoot = patchBootWithMagisk(stockBoot);
                if (!isBootImage(patchedBoot)) {
                    throw new Exception("Patched boot.img is invalid (no ANDROID! magic). Flash stopped.");
                }
                log("[OK] Magisk patched boot ready: " + (patchedBoot.length() / 1024)
                        + " KB, SHA256: " + sha256(patchedBoot));
                UsbDevice device = requireDevice();
                if (device == null) {
                    throw new Exception("Phone not detected. Connect via OTG in Download Mode. "
                            + "Nothing was flashed.");
                }
                flashWithSession(device,
                        pit -> { requireJ7Layout(pit);
                            return FlashPlan.build(tars, pit, patchedBoot, bundledTwrpFile, this::log); },
                        false);
                log("[OK] Stock + TWRP + Magisk flashed in one session: PASS.");
                onFlashSuccess(true, true);
            } catch (Exception e) {
                onFlashFailure(e);
            } finally {
                busy = false;
            }
        });
    }

    /** Copy/extract selected stock zip or BL/AP/CP/CSC tars, verify MD5, sort. */
    private List<Tar> collectStockTars(List<Uri> uris) throws Exception {
        List<Tar> tars = new ArrayList<>();
        List<File> pickedFiles = new ArrayList<>();
        for (Uri uri : uris) {
            File picked = copyUriToCache(uri);
            String block = codenameBlockReason(picked.getName());
            if (block != null) throw new Exception(block);
            if (picked.getName().toLowerCase(Locale.US).endsWith(".zip")) {
                log("Extracting BL/AP/CP/CSC from zip: " + picked.getName());
                pickedFiles.addAll(extractStockZip(picked));
            } else {
                pickedFiles.add(picked);
            }
        }
        if (pickedFiles.isEmpty()) {
            throw new Exception("No BL/AP/CP/CSC .tar.md5 inside the zip.");
        }
        for (File picked : pickedFiles) {
            String block = codenameBlockReason(picked.getName());
            if (block != null) throw new Exception(block);
            if (!Tar.looksLikeTar(picked)) {
                throw new Exception(picked.getName() + " is not a tar file. Provide BL/AP/CP/CSC .tar.md5.");
            }
            Tar tar = Tar.open(picked);
            Boolean md5 = tar.verifyMd5Trailer();
            if (Boolean.FALSE.equals(md5)) {
                throw new Exception(picked.getName() + " MD5 mismatch — corrupted download.");
            }
            if (Boolean.TRUE.equals(md5)) log("[OK] " + picked.getName() + " checksum verified.");
            tars.add(tar);
        }
        // Zip has both CSC + HOME_CSC: keep CSC, drop HOME_CSC.
        // Fresh start: old ROM/data removed. CSC wipes cache/
        // userdata; HOME_CSC keeps data.
        boolean hasHome = false, hasCsc = false;
        for (Tar t : tars) {
            String n = t.file.getName().toUpperCase(Locale.US);
            if (n.startsWith("HOME_CSC")) hasHome = true;
            if (n.startsWith("CSC_") || n.startsWith("CSC-")) hasCsc = true;
        }
        if (hasHome && hasCsc) {
            tars.removeIf(t -> t.file.getName().toUpperCase(Locale.US)
                    .startsWith("HOME_CSC"));
            log("[OK] Zip had both CSC + HOME_CSC. Using CSC, skipping HOME_CSC.");
            log("[!!] CSC: old ROM/data wiped fresh; setup will ask for Google login.");
        }
        // BL, AP, CP, CSC, USERDATA order
        tars.sort((a, b) -> Integer.compare(stockOrder(a.file.getName()),
                stockOrder(b.file.getName())));
        return tars;
    }

    private void handleStock(List<Uri> uris) {
        if (busy) return;
        busy = true;
        worker.execute(() -> {
            try {
                List<Tar> tars = collectStockTars(uris);
                FlashPlan.validateLz4(tars, this::log);
                runOnUiThread(() -> rebootCheck.setChecked(true));
                log("Stock ROM: auto-reboot after flash turned ON.");
                for (Tar t : tars) {
                    String n = t.file.getName().toUpperCase(Locale.US);
                    if (n.startsWith("CSC_") || n.startsWith("CSC-")) {
                        log("[!!] CSC: old ROM/data wiped fresh; setup will ask for Google login.");
                    }
                    if (n.startsWith("HOME_CSC")) log("[OK] HOME_CSC: data is kept.");
                }
                UsbDevice device = requireDevice();
                if (device == null) throw new Exception("Phone not detected. Connect via OTG in Download Mode.");
                flashWithSession(device,
                        pit -> FlashPlan.build(tars, pit, null, null, this::log), true);
                onFlashSuccess(false);
            } catch (Exception e) {
                onFlashFailure(e);
            } finally {
                busy = false;
            }
        });
    }

    private List<File> extractStockZip(File zip) throws Exception {
        // SAMFW zip ZIP64 + data descriptor use kore: local header-e size
        // 0 thake, ZipInputStream "invalid entry size (expected 0...)"
        // diye fail kore. StockZip central directory theke pore.
        File dir = new File(getCacheDir(), "stockzip");
        List<File> out = StockZip.extract(zip, dir, base -> {
            String upper = base.toUpperCase(Locale.US);
            return (upper.startsWith("BL_") || upper.startsWith("AP_")
                    || upper.startsWith("CP_") || upper.startsWith("CSC_")
                    || upper.startsWith("HOME_CSC") || upper.startsWith("USERDATA"))
                    && (upper.endsWith(".TAR.MD5") || upper.endsWith(".TAR"));
        }, this::log);
        log("Extracted " + out.size() + " files from zip.");
        return out;
    }

    private int stockOrder(String name) {
        String n = name.toUpperCase(Locale.US);
        if (n.startsWith("BL")) return 0;
        if (n.startsWith("AP")) return 1;
        if (n.startsWith("CP")) return 2;
        if (n.startsWith("CSC") || n.startsWith("HOME_CSC")) return 3;
        if (n.startsWith("USERDATA")) return 4;
        return 5;
    }

    private void handleRomZip(Uri uri) {
        worker.execute(() -> {
            try {
                File picked = copyUriToCache(uri);
                String block = codenameBlockReason(picked.getName());
                if (block != null) { log("[X] " + block); return; }
                try (ZipFile zip = new ZipFile(picked)) {
                    ZipEntry script = zip.getEntry("META-INF/com/google/android/updater-script");
                    if (script == null) {
                        log("[X] Not a flashable ROM zip (no updater-script). "
                                + "For stock firmware, extract BL/AP/CP/CSC tars and use the Stock button.");
                        return;
                    }
                    byte[] buf = new byte[(int) Math.min(script.getSize(), 200000)];
                    int read = 0;
                    try (InputStream in = zip.getInputStream(script)) {
                        int n;
                        while (read < buf.length && (n = in.read(buf, read, buf.length - read)) > 0) read += n;
                    }
                    String text = new String(buf, 0, read, StandardCharsets.UTF_8);
                    boolean hasAssert = text.contains("ro.product.device") || text.contains("ro.build.product");
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("ro\\.product\\.device[^a-zA-Z0-9_.-]*([a-zA-Z0-9_.,-]+)")
                            .matcher(text);
                    String devices = m.find() ? m.group(1) : "(not listed)";
                    log(hasAssert ? "[OK] ROM zip device assert: " + devices
                            + " - make sure it matches the connected model."
                            : "[!] ROM zip has no device assert. Flash only if sure it matches your model.");
                    log("ROM flash sequence:");
                    log("1) Copy the ROM zip to SD card / internal storage (SD card is safe before Format Data).");
                    log("2) Flash a recovery for your model and enter it.");
                    log("3) Wipe > Format Data > yes.");
                    log("4) Install > select ROM zip > swipe. Flash GApps before reboot if needed.");
                    log("5) Wipe Cache/Dalvik > Reboot System. First boot 5-10 min.");
                }
            } catch (Exception e) {
                log("[X] ROM check fail: " + e.getMessage());
            }
        });
    }

    private void showFrpInfo() {
        new AlertDialog.Builder(this)
                .setTitle("FRP / OEM Unlock")
                .setMessage("With FRP lock on, custom flashing is rejected "
                        + "('Blocked by FRP lock'). This app does not bypass FRP.\n\n"
                        + "Legitimate path (your own phone):\n"
                        + "1) Boot Android normally and sign in with the Google account already on the phone.\n"
                        + "2) Settings > About phone > Software information > tap Build number 7 times.\n"
                        + "3) Settings > Developer options > turn OEM unlocking ON.\n"
                        + "4) Then enter Download Mode and flash with this app.\n\n"
                        + "On the Download Mode screen, 'FRP LOCK: OFF' and 'OEM LOCK: OFF' "
                        + "mean flashing is allowed. If you do not know the account, "
                        + "visit a Samsung service centre with proof of purchase.")
                .setPositiveButton("Got it", null)
                .show();
    }

    // ------------------------------------------------------------ USB link

    static final class UsbLink implements Odin.Transport {
        private final UsbDeviceConnection conn;
        private final UsbEndpoint epIn;
        private final UsbEndpoint epOut;
        private final boolean gadgetSerial;
        private final java.util.function.Consumer<String> log;
        private final List<UsbInterface> claimed = new ArrayList<>();
        int lastWriteResult = 0;

        private UsbLink(UsbDeviceConnection conn, UsbEndpoint epIn, UsbEndpoint epOut,
                        boolean gadgetSerial, java.util.function.Consumer<String> log) {
            this.conn = conn;
            this.epIn = epIn;
            this.epOut = epOut;
            this.gadgetSerial = gadgetSerial;
            this.log = log;
        }

        static UsbLink open(Context ctx, UsbManager manager, UsbDevice device,
                            java.util.function.Consumer<String> log) throws Exception {
            // On stale handle, rescan for a fresh device.
            boolean present = false;
            UsbDevice fresh = null;
            for (UsbDevice d : manager.getDeviceList().values()) {
                if (d.getDeviceId() == device.getDeviceId()) present = true;
                if (d.getVendorId() == device.getVendorId()
                        && d.getProductId() == device.getProductId()) fresh = d;
            }
            if (!present) {
                if (fresh == null) {
                    throw new Exception("Phone not in USB list (disconnected). "
                            + "Unplug, reconnect, and try when detected.");
                }
                log.accept("Stale USB handle, rescanned and took fresh device: "
                        + String.format(Locale.US, "%04X:%04X",
                        fresh.getVendorId(), fresh.getProductId()));
                device = fresh;
            }
            UsbDeviceConnection conn = manager.openDevice(device);
            if (conn == null) throw new Exception("Could not open USB device. Did you tap Allow?");
            UsbEndpoint in = null, out = null;
            UsbInterface dataIface = null, commIface = null;
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                UsbInterface iface = device.getInterface(i);
                if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_COMM) commIface = iface;
                UsbEndpoint ifaceIn = null, ifaceOut = null;
                for (int e = 0; e < iface.getEndpointCount(); e++) {
                    UsbEndpoint ep = iface.getEndpoint(e);
                    if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                    if (ep.getDirection() == UsbConstants.USB_DIR_IN) ifaceIn = ep;
                    else ifaceOut = ep;
                }
                if (ifaceIn != null && ifaceOut != null) {
                    in = ifaceIn; out = ifaceOut; dataIface = iface;
                }
            }
            if (in == null || out == null || dataIface == null) {
                conn.close();
                throw new Exception("Bulk endpoint not found. Is the phone really in Download Mode?");
            }
            log.accept(String.format(Locale.US,
                    "USB data interface id=%d class=%d subclass=%d, epOut=0x%02X (max %d), epIn=0x%02X (max %d)",
                    dataIface.getId(), dataIface.getInterfaceClass(),
                    dataIface.getInterfaceSubclass(), out.getAddress(), out.getMaxPacketSize(),
                    in.getAddress(), in.getMaxPacketSize()));
            // Claim data interface first. Claiming comm too can
            // make the Gadget Serial bootloader stop bulk writes.
            if (!conn.claimInterface(dataIface, true)) {
                conn.close();
                throw new Exception("USB data interface claim failed. Unplug and reconnect.");
            }
            // Set alt setting (Heimdall/odin4 "Setting up interface" step).
            // Without it some Gadget Serial bootloaders NAK bulk OUT.
            boolean altOk = conn.setInterface(dataIface);
            log.accept("Set alt setting: " + altOk);
            // Claim comm interface too: if host cdc_acm driver holds it,
            // data endpoint writes can stall.
            if (commIface != null) {
                boolean commClaim = conn.claimInterface(commIface, true);
                boolean commAlt = commClaim && conn.setInterface(commIface);
                log.accept("Comm interface claim=" + commClaim + " alt=" + commAlt);
            }
            // CDC setup disabled: Heimdall/libusb path needs no line coding/DTR,
            // and it can stop bulk OUT on Gadget Serial bootloaders.
            if (false && commIface != null) {
                byte[] lineCoding = new byte[7];
                int baud = 115200;
                lineCoding[0] = (byte) baud;
                lineCoding[1] = (byte) (baud >> 8);
                lineCoding[2] = (byte) (baud >> 16);
                lineCoding[3] = (byte) (baud >> 24);
                lineCoding[4] = 0; // 1 stop bit
                lineCoding[5] = 0; // no parity
                lineCoding[6] = 8; // 8 data bits
                int r1 = conn.controlTransfer(0x21, 0x20, 0, commIface.getId(),
                        lineCoding, lineCoding.length, 1000);
                int r2 = conn.controlTransfer(0x21, 0x22, 0x03, commIface.getId(),
                        null, 0, 1000);
                log.accept("CDC setup: lineCoding=" + r1 + " DTR/RTS=" + r2
                        + " (comm interface id=" + commIface.getId() + ", without claim)");
            }
            // Clear halt ekhane korbo na: data toggle reset hoye bootloader-er
            // sathe mismatch hole bulk OUT NAK korte pare. Heimdall-o kore na.
            String product = "";
            try { product = device.getProductName(); } catch (Exception ignored) {}
            boolean gadget = product != null && product.startsWith("Gadget Serial");
            UsbLink link = new UsbLink(conn, in, out, gadget, log);
            link.claimed.add(dataIface);
            if (commIface != null) link.claimed.add(commIface);
            log.accept("USB link ready. Product: " + product + (gadget ? " (Gadget Serial, ZLP mode)" : ""));
            return link;
        }

        @Override
        public boolean write(byte[] data, int offset, int length, int timeoutMs) {
            // Bounded 16 KB pieces (adaptive down to 512 only if rejected).
            // Never hand bulkTransfer the whole 1 MB packet: on this host it
            // fails, and the old fallback then crawled 512 B at a time with
            // a log line per piece until the flash died mid-slice.
            int sent = Odin.writeAllPieces(
                    (d, o, l, t) -> conn.bulkTransfer(epOut, d, o, l, t),
                    data, offset, length, timeoutMs);
            lastWriteResult = sent;
            if (sent < length) {
                log.accept("[X] USB write fail: sent " + sent + "/" + length
                        + " bytes. Check cable/OTG.");
                return false;
            }
            return true;
        }

        @Override
        public int read(byte[] buffer, int length, int timeoutMs) {
            return conn.bulkTransfer(epIn, buffer, 0, length, timeoutMs);
        }

        @Override
        public void sendEmptyPacket() {
            try { conn.bulkTransfer(epOut, new byte[0], 0, 0, 200); } catch (Exception ignored) {}
        }

        @Override
        public boolean needsEmptyPacketAfterCommand() {
            return gadgetSerial;
        }

        void close() {
            try {
                for (UsbInterface i : claimed) conn.releaseInterface(i);
            } catch (Exception ignored) {}
            try { conn.close(); } catch (Exception ignored) {}
        }
    }
}
