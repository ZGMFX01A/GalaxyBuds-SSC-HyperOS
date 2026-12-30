package io.github.wxxsfxyzm.codecinjector.ssc;

import android.app.BroadcastOptions;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothA2dp;
import android.os.Handler;
import android.os.HandlerThread;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.json.JSONException;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothCodecType;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;
import io.github.wxxsfxyzm.codecinjector.core.CodecFeature;
import io.github.wxxsfxyzm.codecinjector.core.CodecInfo;
import io.github.wxxsfxyzm.codecinjector.core.NativeBridge;
import io.github.wxxsfxyzm.codecinjector.core.SystemEffectLink;
import io.github.wxxsfxyzm.codecinjector.core.PortRuntime;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Samsung Seamless Codec with Galaxy Buds: the Buds manager's 360 audio, head tracking and UHQ
 * switches, per-device UHQ, and the SSC playback quality setting.
 */
public final class SscFeature implements CodecFeature {
    /**
     * Galaxy Buds manager apps: the unified manager (Galaxy Buds4 / Buds4 Pro) and the per-model
     * "hearable" managers (Galaxy Buds3 Pro). They share the SPP protocol; their settings code
     * differs (see BudsSettingsBridge).
     */
    static final java.util.List<String> BUDS_MANAGERS = java.util.List.of(
            "com.samsung.accessory.budsunitemgr",
            "com.samsung.accessory.paranmgr");

    static boolean isBudsManager(String packageName) {
        return packageName != null && BUDS_MANAGERS.contains(packageName);
    }
    static final CodecInfo CODEC = new CodecInfo(18, 0x00000001030075ffL, "SSC");
    private static final String TAG = "CodecInjector";
    private static volatile int qualityMode;
    // Buds 或 WebUI 最近一次请求；重协商后重新应用。
    private static volatile Boolean budsSpatial;

    @Override public CodecInfo codec() {
        return CODEC;
    }

    @Override public java.util.List<String> poseSources() {
        return BUDS_MANAGERS;
    }

    @Override public void onProcess(XposedInterface xposed, String processName) {
        for (String manager : BUDS_MANAGERS) {
            if (processName.equals(manager) || processName.startsWith(manager + ":")) {
                BudsPoseTap.install(xposed);
                return;
            }
        }
    }

    @Override public void onPackage(XposedInterface xposed, XposedModuleInterface.PackageReadyParam param) {
        if (SecurityEffectGuard.PACKAGE.equals(param.getPackageName())) {
            try {
                SecurityEffectGuard.install(xposed, param.getApplicationInfo().sourceDir,
                        param.getClassLoader());
            } catch (Throwable error) {
                Log.e("CodecInjectorSecurity", "stage=effect_guard error=" + error);
            }
            return;
        }
        if (!isBudsManager(param.getPackageName())) return;
        try {
            BudsSettingsBridge.install(xposed, param.getApplicationInfo().sourceDir,
                    param.getClassLoader());
        } catch (Throwable error) {
            BudsLog.e("stage=buds_settings error=" + error);
        }
        try {
            SoundEffectEntry.installManager();
            BudsController.install();
        } catch (Throwable error) {
            BudsLog.e("stage=effect_entry error=" + error);
        }
    }

    @Override public void onSystemServer(XposedInterface xposed, ClassLoader loader) {
        try {
            SoundEffectEntry.installSystemServer(xposed, loader);
        } catch (Throwable error) {
            Log.e(TAG, "stage=effect_entry system_server_error=" + error);
        }
    }

    @Override public void onSettings(XposedInterface xposed, ClassLoader loader) {
        try {
            SettingsQualityBridge.install(xposed, loader);
        } catch (Throwable error) {
            Log.e("CodecInjectorSettings", "stage=settings_quality error=" + error);
        }
        try {
            SoundEffectEntry.installSettings(xposed, loader);
        } catch (Throwable error) {
            Log.e("CodecInjectorSettings", "stage=effect_entry error=" + error);
        }
    }

    private static volatile XposedInterface xposed;

    /** Bluetooth-side events: logcat and the LSPosed log. */
    private static void log(String message) {
        Log.w(TAG, message);
        XposedInterface module = xposed;
        if (module != null) module.log(Log.WARN, TAG, message);
    }

    @Override public void onBluetooth(BluetoothHost host) {
        xposed = host.xposed;
        SharedPreferences prefs = io.github.wxxsfxyzm.codecinjector.core.Prefs.open(
                host.context.createDeviceProtectedStorageContext(), "codecinjector_ssc", "ssc_port");
        StatusWriter writer = new StatusWriter(host, prefs);
        writer.listen();
        PortRuntime.setSpatialListener(enabled -> {
            budsSpatial = enabled;
            writer.refresh();
        });
        PortRuntime.setControlListener((action, reqId, result) -> {
            writer.noteControl(action, reqId, result);
            writer.refresh();
        });
        registerSpatial(host, writer);
        registerUhq(host, prefs, writer);
        registerQuality(host, writer);
    }

    // Buds 开关和重新协商沿用同一个请求状态。
    private static void registerSpatial(BluetoothHost host, StatusWriter writer) {
        // 360 audio switch from the Buds manager's settings page; accepted only from it.
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (!isBudsManager(getSentFromPackage())) {
                    log("stage=buds_spatial rejected_sender=" + getSentFromPackage());
                    return;
                }
                budsSpatial = intent.getBooleanExtra(BudsSettingsBridge.EXTRA_ENABLED, true);
                NativeBridge.setSpatial(budsSpatial);
                writer.refresh();
                // HyperOS' sound effect only follows the switch while the Buds are the SSC device.
                try {
                    BluetoothDevice active = host.activeDevice();
                    if (active != null && CODEC.matches(host.codecStatus(active).getCodecConfig())) {
                        SystemEffectLink.send(ctx, budsSpatial, active.getAddress());
                    }
                } catch (Exception error) {
                    log("stage=buds_spatial active=" + error.getClass().getSimpleName());
                }
            }
        }, new IntentFilter(BudsSettingsBridge.ACTION_SPATIAL), null, host.handler,
                Context.RECEIVER_EXPORTED);
        host.addCodecListener((device, status) -> {
            Boolean spatial = budsSpatial;
            if (spatial != null && CODEC.matches(status.getCodecConfig())) {
                host.handler.post(() -> {
                    NativeBridge.setSpatial(spatial);
                    // HyperOS keeps one effect for all Bluetooth devices: apply the Buds' own.
                    SystemEffectLink.send(host.context, spatial, device.getAddress());
                });
            }
        });
    }

    /** Bitrate mode chosen in developer options; adaptive again on every new connection. */
    private static void setQualityMode(Context context, int mode) {
        qualityMode = mode >= 0 && mode <= 3 ? mode : 0;
        SscNative.nativeSetQualityMode(qualityMode);
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        context.sendBroadcast(new Intent(SettingsQualityBridge.ACTION_STATE)
                .setPackage(PortRuntime.SETTINGS)
                .putExtra(SettingsQualityBridge.EXTRA_MODE, qualityMode), null, options.toBundle());
    }

    private static void registerQuality(BluetoothHost host, StatusWriter writer) {
        SscNative.nativeSetQualityMode(0);
        IntentFilter filter = new IntentFilter();
        filter.addAction(SettingsQualityBridge.ACTION_SET);
        filter.addAction(SettingsQualityBridge.ACTION_QUERY);
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (!PortRuntime.SETTINGS.equals(getSentFromPackage())) {
                    log("stage=ssc_quality rejected_sender=" + getSentFromPackage());
                    return;
                }
                int mode = SettingsQualityBridge.ACTION_SET.equals(intent.getAction())
                        ? intent.getIntExtra(SettingsQualityBridge.EXTRA_MODE, 0) : qualityMode;
                setQualityMode(ctx, mode);
                writer.refresh();
            }
        }, filter, null, host.handler, Context.RECEIVER_EXPORTED);
    }

    private static boolean hasMandatory(BluetoothCodecStatus status) {
        for (BluetoothCodecConfig config : status.getCodecsSelectableCapabilities()) {
            if (config.getCodecType() == BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC) return true;
        }
        return false;
    }

    /**
     * Renegotiates the device's SSC stream at 96 kHz (UHQ) or 48 kHz when its current rate differs.
     * Does nothing while the device is not streaming SSC.
     */
    private static void selectSscRate(BluetoothHost host, BluetoothDevice device, boolean uhq)
            throws ReflectiveOperationException {
        BluetoothCodecStatus status = host.codecStatus(device);
        BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
        if (!CODEC.matches(current)) {
            log("stage=uhq_select skipped=not_ssc");
            return;
        }
        BluetoothCodecType type = current.getExtendedCodecType();
        int rate = uhq ? BluetoothCodecConfig.SAMPLE_RATE_96000 : BluetoothCodecConfig.SAMPLE_RATE_48000;
        if (current.getSampleRate() == rate) {
            log("stage=uhq_select unchanged rate=" + (uhq ? 96000 : 48000));
            return;
        }
        host.setCodecConfigPreference(device, new BluetoothCodecConfig.Builder()
                .setExtendedCodecType(type)
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(rate)
                .setBitsPerSample(current.getBitsPerSample())
                .setChannelMode(current.getChannelMode())
                .build());
        log("stage=uhq_select rate=" + (uhq ? 96000 : 48000));
    }

    /**
     * Per-device UHQ, kept in the Bluetooth process so it applies before the manager runs. Codec
     * selection in the native stack does not know the peer, so the preference of the device that is
     * connecting is handed to it at CONNECTING (before AVDTP configuration); the first SSC codec
     * configuration of each connection is then checked once and renegotiated if it does not match
     * (e.g. two devices connecting at the same time). Later codec changes are the user's.
     */
    private static void registerUhq(BluetoothHost host, SharedPreferences prefs, StatusWriter writer) {
        // Addresses with an A2DP connection in progress or up, and those whose first SSC codec
        // configuration was already checked; both cleared on disconnect.
        Set<String> pendingCheck = ConcurrentHashMap.newKeySet();
        Set<String> checked = ConcurrentHashMap.newKeySet();
        SscNative.nativeSetUhq(false);
        registerControls(host, prefs, writer);
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (!isBudsManager(getSentFromPackage())) {
                    log("stage=buds_uhq rejected_sender=" + getSentFromPackage());
                    return;
                }
                String address = intent.getStringExtra(BudsSettingsBridge.EXTRA_ADDRESS);
                if (address == null || !BluetoothAdapter.checkBluetoothAddress(address)) return;
                boolean on = intent.getBooleanExtra(BudsSettingsBridge.EXTRA_ENABLED, false);
                boolean changed = prefs.getBoolean(BudsSettingsBridge.uhqKey(address), false) != on;
                prefs.edit().putBoolean(BudsSettingsBridge.uhqKey(address), on).apply();
                log("stage=buds_uhq enabled=" + on + " changed=" + changed);
                if (!changed) return;
                SscNative.nativeSetUhq(on);
                writer.refresh();
                try {
                    selectSscRate(host, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address), on);
                } catch (Exception error) {
                    log("stage=uhq_select error=" + error.getClass().getSimpleName());
                }
            }
        }, new IntentFilter(BudsSettingsBridge.ACTION_UHQ), null, host.handler,
                Context.RECEIVER_EXPORTED);

        host.addConnectionListener((device, state) -> {
            String address = device.getAddress();
            if (state == BluetoothProfile.STATE_CONNECTING || state == BluetoothProfile.STATE_CONNECTED) {
                // New connection: before AVDTP configuration.
                if (pendingCheck.add(address)) {
                    SscNative.nativeSetUhq(prefs.getBoolean(BudsSettingsBridge.uhqKey(address), false));
                    host.handler.post(() -> {
                        setQualityMode(host.context, 0);
                        writer.refresh();
                    });
                }
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                pendingCheck.remove(address);
                checked.remove(address);
            }
        });
        host.addCodecListener((device, status) -> {
            // First SSC configuration of this connection: correct the rate once. When the buds open
            // the stream, their SET_CONFIGURATION is reported before the peer's capabilities are
            // known; A2dpCodecConfig refuses a preference until SBC is selectable ("must have
            // mandatory codec before changing"), so wait for the report that has it.
            if (!CODEC.matches(status.getCodecConfig()) || !hasMandatory(status)
                    || !checked.add(device.getAddress())) {
                return;
            }
            boolean uhq = prefs.getBoolean(BudsSettingsBridge.uhqKey(device.getAddress()), false);
            log("stage=uhq_check uhq=" + uhq + " current=" + status.getCodecConfig().getSampleRate());
            host.handler.post(() -> {
                SscNative.nativeSetUhq(uhq);
                writer.refresh();
                try {
                    selectSscRate(host, device, uhq);
                } catch (Exception error) {
                    log("stage=uhq_select error=" + error.getClass().getSimpleName());
                }
            });
        });
        log("stage=uhq_connection installed=1");
    }

    // 仅接收显式发往蓝牙进程且发送者持有 DUMP 权限的 WebUI 命令。
    private static final String PREFIX = "io.github.wxxsfxyzm.codecinjector.action.";

    private static void registerControls(BluetoothHost host, SharedPreferences prefs, StatusWriter writer) {
        IntentFilter filter = new IntentFilter();
        filter.addAction(PREFIX + "SET_UHQ");
        filter.addAction(PREFIX + "SET_QUALITY");
        filter.addAction(PREFIX + "QUERY_STATUS");
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null || !PortRuntime.BLUETOOTH.equals(intent.getPackage())) return;
                String action = intent.getAction();
                String reqId = intent.getStringExtra("req_id");
                String resultMsg = "ok";
                try {
                    if ((PREFIX + "SET_UHQ").equals(action)) {
                        resultMsg = applyUhq(host, prefs, intent);
                    } else if ((PREFIX + "SET_QUALITY").equals(action)) {
                        int mode = intent.getIntExtra("mode", -1);
                        if (mode < 0 || mode > 3) throw new IllegalArgumentException("mode");
                        setQualityMode(ctx, mode);
                        resultMsg = "quality_mode=" + mode;
                    } else if ((PREFIX + "QUERY_STATUS").equals(action)) {
                        resultMsg = "queried";
                    }
                } catch (Throwable error) {
                    // 设备可能已断开，记录失败原因供 WebUI 明确提示，并重新读取实际协商结果。
                    resultMsg = "error:" + (error.getMessage() != null
                            ? error.getMessage() : error.getClass().getSimpleName());
                    Log.e(TAG, "stage=ssc_control action=" + action, error);
                }
                writer.noteControl(action, reqId, resultMsg);
                if ((PREFIX + "QUERY_STATUS").equals(action)) writer.query();
                else writer.refresh();
            }
        }, filter, android.Manifest.permission.DUMP, host.handler, Context.RECEIVER_EXPORTED);
    }

    // 先持久化设备偏好，再请求当前 SSC 流重协商，不能把偏好当作实际采样率。
    private static String applyUhq(BluetoothHost host, SharedPreferences prefs, Intent intent)
            throws ReflectiveOperationException {
        String address = intent.getStringExtra("address");
        BluetoothDevice device = address == null ? host.activeDevice()
                : BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address);
        if (device == null) throw new IllegalStateException("no_active_device");
        if (!intent.hasExtra("enabled")) throw new IllegalArgumentException("enabled");
        boolean on = intent.getBooleanExtra("enabled", false);
        prefs.edit().putBoolean(BudsSettingsBridge.uhqKey(device.getAddress()), on).apply();
        SscNative.nativeSetUhq(on);
        BluetoothCodecStatus status = host.codecStatus(device);
        BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
        if (!CODEC.matches(current)) {
            return "saved_pref_not_ssc";
        }
        selectSscRate(host, device, on);
        return on ? "uhq_96k_requested" : "std_48k_requested";
    }

    /** 串行写盘，不在蓝牙回调或编码线程做文件 I/O。 */
    private static final class StatusWriter {
        // 仅活动编码器周期刷新；路由切换后再采样一次，等待栈完成异步初始化。
        private static final long PERIOD_MS = 2000;
        private static final long STREAM_IDLE_MS = 3500;
        private final BluetoothHost host;
        private final SharedPreferences prefs;
        private final Handler worker;
        private final Runnable tick = () -> write(false);
        private long lastFrames = -1;
        private long lastFrameAdvanceMs = 0;
        private volatile String lastControlAction = "";
        private volatile String lastControlReqId = "";
        private volatile String lastControlResult = "";
        private volatile long lastControlTs = 0;

        StatusWriter(BluetoothHost host, SharedPreferences prefs) {
            this.host = host;
            this.prefs = prefs;
            HandlerThread thread = new HandlerThread("SscStatus");
            thread.start();
            worker = new Handler(thread.getLooper());
        }

        void noteControl(String action, String reqId, String result) {
            lastControlAction = action == null ? "" : action;
            lastControlReqId = reqId == null ? "" : reqId;
            lastControlResult = result == null ? "" : result;
            lastControlTs = System.currentTimeMillis();
        }

        // 连接事件在服务处理前触发，活跃设备及播放事件补齐后续路由变化。
        void listen() {
            host.addConnectionListener((device, state) -> routeChanged());
            host.addCodecListener((device, status) -> routeChanged());
            IntentFilter routes = new IntentFilter(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED);
            routes.addAction("android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED");
            host.context.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) {
                    routeChanged();
                }
            }, routes, null, host.handler, Context.RECEIVER_EXPORTED);
            refresh();
        }

        private void routeChanged() {
            refresh();
            worker.postDelayed(this::refresh, PERIOD_MS);
        }

        void refresh() { worker.post(tick); }
        void query() { worker.post(() -> write(true)); }

        // 只有完整写入后才替换旧文件，root 可读，无需公开设备地址给其他应用。
        private void write(boolean query) {
            worker.removeCallbacks(tick);
            try {
                long[] stats = SscNative.nativeGetStats();
                if (stats[0] != 0) worker.postDelayed(tick, PERIOD_MS);
                String json = snapshot(stats).toString();
                if (query) Log.w("CodecInjectorStatus", json);
                File dir = host.context.createDeviceProtectedStorageContext().getFilesDir();
                File tmp = new File(dir, "ssc_status.json.tmp");
                try (FileOutputStream output = new FileOutputStream(tmp)) {
                    output.write(json.getBytes(StandardCharsets.UTF_8));
                }
                if (!tmp.canRead() || !tmp.renameTo(new File(dir, "ssc_status.json"))) {
                    throw new IOException("Cannot publish " + tmp);
                }
            } catch (Throwable error) {
                // 状态导出失败只记日志，不能中断蓝牙服务。
                Log.w(TAG, "stage=ssc_status", error);
            }
        }

        // 空闲时使用 A2DP 当前协商配置，保留上次会话计数，避免显示历史码率。
        private JSONObject snapshot(long[] s) throws JSONException {
            BluetoothDevice device = null;
            BluetoothCodecConfig config = null;
            String name = "";
            try {
                device = host.activeDevice();
                BluetoothCodecStatus status = device == null ? null : host.codecStatus(device);
                config = status == null ? null : status.getCodecConfig();
                if (device != null && device.getName() != null) name = device.getName();
            } catch (Throwable error) {
                // 服务初始化或关闭期间 A2DP 暂不可用，仍导出原生统计。
                Log.w(TAG, "stage=ssc_status route=" + error);
            }
            long now = System.currentTimeMillis();
            boolean active = s[0] != 0;
            // 依据编码帧增量判断是否真正处于实时编码中，区分“编码器待机”与“实时出包”。
            if (!active || s[8] < lastFrames) {
                lastFrames = s[8];
                lastFrameAdvanceMs = 0;
            } else if (s[8] > lastFrames) {
                lastFrames = s[8];
                lastFrameAdvanceMs = now;
            }
            boolean streaming = active && s[2] > 0 && lastFrameAdvanceMs > 0
                    && (now - lastFrameAdvanceMs) <= STREAM_IDLE_MS;
            int type = config != null ? config.getCodecType() : active ? CODEC.index : -1;
            String codecName = "";
            if (type == CODEC.index) {
                codecName = CODEC.name;
            } else if (config != null) {
                BluetoothCodecType extType = config.getExtendedCodecType();
                codecName = extType != null ? extType.getCodecName() : "";
            }
            String addr = device == null ? "" : device.getAddress();
            int deviceUhqPref = !addr.isEmpty()
                    ? (prefs.getBoolean(BudsSettingsBridge.uhqKey(addr), false) ? 1 : 0)
                    : (s[7] != 0 ? 1 : 0);
            return new JSONObject().put("ts_ms", now)
                    .put("active", s[0]).put("streaming", streaming ? 1 : 0)
                    .put("codec_type", type)
                    .put("codec_name", codecName)
                    .put("sample_rate", active && type == CODEC.index ? s[1] : sampleRate(config))
                    .put("bits_per_sample", type == CODEC.index ? 24 : bitDepth(config))
                    .put("bitrate_bps", streaming ? s[2] : 0)
                    .put("last_bitrate_bps", s[2]).put("mtu", s[3]).put("is_edr", s[4])
                    .put("supports_3mbps", s[5]).put("quality_mode", s[6])
                    .put("uhq_preferred", deviceUhqPref)
                    .put("encoded_frames", s[8]).put("enqueued_packets", s[9])
                    .put("spatial_enabled", Boolean.TRUE.equals(budsSpatial) ? 1 : 0)
                    .put("dolby_running", s[10]).put("device_name", name)
                    .put("device_address", addr)
                    .put("last_control_action", lastControlAction)
                    .put("last_control_req_id", lastControlReqId)
                    .put("last_control_result", lastControlResult)
                    .put("last_control_ts", lastControlTs);
        }

        // BluetoothCodecConfig 返回单选位掩码，JSON 对外使用 Hz 和 bit。
        private static int sampleRate(BluetoothCodecConfig config) {
            if (config == null) return 0;
            switch (config.getSampleRate()) {
                case BluetoothCodecConfig.SAMPLE_RATE_44100: return 44100;
                case BluetoothCodecConfig.SAMPLE_RATE_48000: return 48000;
                case BluetoothCodecConfig.SAMPLE_RATE_88200: return 88200;
                case BluetoothCodecConfig.SAMPLE_RATE_96000: return 96000;
                case BluetoothCodecConfig.SAMPLE_RATE_176400: return 176400;
                case BluetoothCodecConfig.SAMPLE_RATE_192000: return 192000;
                default: return 0;
            }
        }

        private static int bitDepth(BluetoothCodecConfig config) {
            if (config == null) return 0;
            switch (config.getBitsPerSample()) {
                case BluetoothCodecConfig.BITS_PER_SAMPLE_16: return 16;
                case BluetoothCodecConfig.BITS_PER_SAMPLE_24: return 24;
                case BluetoothCodecConfig.BITS_PER_SAMPLE_32: return 32;
                default: return 0;
            }
        }
    }
}
